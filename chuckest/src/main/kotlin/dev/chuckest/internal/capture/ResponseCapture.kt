package dev.chuckest.internal.capture

import dev.chuckest.api.BodyDecoder
import dev.chuckest.api.ContentEncodingDecoder
import dev.chuckest.internal.decoding.ContentDecoderChain
import dev.chuckest.internal.support.hasBody
import dev.chuckest.internal.support.valueCaseInsensitive
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Source
import okio.buffer

/**
 * Bounded, non-invasive response-body capture (F009, F010, F011, F012, F024).
 *
 * Wraps the original response [okhttp3.ResponseBody] in a [BoundedTeeSource]:
 * every byte the caller reads is forwarded unchanged, while at most
 * [maxContentLength] bytes are copied into a bounded in-memory preview.
 *
 * The terminal capture event is fired exactly once — on EOF, on close, or on
 * an upstream read error (F009). Capture failures never propagate to the
 * caller (F012): a capture error keeps the caller's bytes and exceptions
 * identical to an uninstrumented client.
 *
 * [alwaysRead] (F011) is opt-in: when enabled, the unread remainder of a
 * finite body is drained through the tee on close. An infinite stream is not
 * promised to finish — the drain may block until cancellation (documented
 * boundary of F011/F024).
 *
 * Content decoding runs only against the bounded raw preview during [result],
 * so the application decoded body and network bytes remain separate.
 */
internal class ResponseCapture private constructor(
    private val maxContentLength: Long,
    private val contentEncoding: String?,
    private val bodyDecoders: List<BodyDecoder>,
    private val contentEncodingDecoders: List<ContentEncodingDecoder>,
    private val tee: BoundedTeeSource,
    val response: Response,
) {
    /**
     * Builds the capture result from the tee's finalized state. Separates
     * (F010):
     * - [Result.rawBytes] — bounded preview, at most [maxContentLength];
     * - [Result.observedBytes] — bytes the capture pipeline saw from the
     * upstream source (what was actually read, never the full advertised
     * Content-Length for a partially-read stream);
     * - the declared Content-Length stays in the response headers verbatim.
     */
    fun result(): Result {
        val raw = tee.capturedBytes()
        val observed = tee.observedBytes

        // F021/F044: image/* bodies are stored as raw bytes (never decoded as
        // text), bounded by MAX_BLOB_SIZE like the pinned upstream. Huge
        // images fall through to the normal decode path, whose binary
        // detection yields the "omitted" state.
        val contentTypeString = response.body?.contentType()?.toString()
        val isImageContentType = contentTypeString?.startsWith("image/", ignoreCase = true) == true
        if (isImageContentType && raw.size < MAX_BLOB_SIZE) {
            return Result(raw, "", false, observed, observed > maxContentLength || tee.isPartial, raw)
        }

        val resolved = ContentDecoderChain.resolveContentEncoding(
            raw,
            contentEncoding,
            contentEncodingDecoders,
            maxContentLength,
        )
        val (text, isEncoded) = ContentDecoderChain.displayText(
            resolved = resolved,
            isRequest = false,
            request = response.request,
            response = response,
            bodyDecoders = bodyDecoders,
        )
        val truncated = observed > maxContentLength || resolved.truncated || tee.isPartial
        val finalText =
            if (truncated) text + RequestCapture.TRUNCATION_MARKER else text
        return Result(
            rawBytes = raw,
            bodyText = finalText,
            isEncoded = isEncoded,
            observedBytes = observed,
            truncated = truncated,
        )
    }

    /**
     * Decoded/observed capture result. `rawBytes` holds the bounded preview;
     * `observedBytes` is the real byte count seen by the capture pipeline.
     */
    data class Result(
        val rawBytes: ByteArray,
        val bodyText: String,
        val isEncoded: Boolean,
        val observedBytes: Long,
        val truncated: Boolean,
        val imageBytes: ByteArray? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Result) return false
            return rawBytes.contentEquals(other.rawBytes) &&
                bodyText == other.bodyText &&
                isEncoded == other.isEncoded &&
                observedBytes == other.observedBytes &&
                truncated == other.truncated &&
                (imageBytes?.let { img -> other.imageBytes != null && img.contentEquals(other.imageBytes) }
                    ?: (other.imageBytes == null))
        }

        override fun hashCode(): Int {
            var result = rawBytes.contentHashCode()
            result = 31 * result + bodyText.hashCode()
            result = 31 * result + isEncoded.hashCode()
            result = 31 * result + observedBytes.hashCode()
            result = 31 * result + truncated.hashCode()
            result = 31 * result + (imageBytes?.contentHashCode() ?: 0)
            return result
        }
    }

    companion object {
        /** Upstream parity: image bytes stored raw only below 1 MB (F021). */
        const val MAX_BLOB_SIZE: Long = 1_000_000L

        /**
         * Starts response-body capture for [response]. Returns `null` when
         * there is nothing to capture: `maxContentLength <= 0`, a null body,
         * or a body-less response per `hasBody` rules (F022: HEAD never,
         * 1xx/204/304 only when headers advertise a body).
         *
         * [onFinalized] is invoked exactly once on EOF/close/error with this
         * capture and its tee; the interceptor uses it to dispatch the
         * terminal collector event.
         */
        fun start(
            response: Response,
            maxContentLength: Long,
            alwaysRead: Boolean,
            bodyDecoders: List<BodyDecoder> = emptyList(),
            contentEncodingDecoders: List<ContentEncodingDecoder> = emptyList(),
            onFinalized: (ResponseCapture, BoundedTeeSource) -> Unit,
        ): ResponseCapture? {
            if (maxContentLength <= 0L) return null
            val body = response.body ?: return null
            if (!response.hasBody()) return null
            val contentType = body.contentType()?.toString()
            val tee = BoundedTeeSource(body.source(), maxContentLength, body.contentLength())
            val wrappedSource: Source = if (alwaysRead) DepletingSource(tee) else tee
            // Keep the declared content type/length verbatim so the caller
            // sees the same headers as without the interceptor (F010).
            val wrapped = response.newBuilder()
                .body(
                    wrappedSource.buffer().asResponseBody(
                        contentType?.toMediaTypeOrNull(),
                        body.contentLength(),
                    ),
                )
                .build()
            val capture = ResponseCapture(
                maxContentLength = maxContentLength,
                contentEncoding = response.headers.valueCaseInsensitive("Content-Encoding"),
                bodyDecoders = bodyDecoders,
                contentEncodingDecoders = contentEncodingDecoders,
                tee = tee,
                response = wrapped,
            )
            // The consumer only receives the response after the interceptor
            // returns, so binding the hook here cannot miss a finalization.
            tee.onFinalized = {
                try {
                    onFinalized(capture, tee)
                } catch (t: Throwable) {
                    // F012: finalization failures are contained.
                }
            }
            return capture
        }
    }
}
