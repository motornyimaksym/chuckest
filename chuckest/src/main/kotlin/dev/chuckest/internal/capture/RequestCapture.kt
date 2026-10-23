package dev.chuckest.internal.capture

import dev.chuckest.api.BodyDecoder
import dev.chuckest.api.ContentEncodingDecoder
import dev.chuckest.internal.decoding.ContentDecoderChain
import dev.chuckest.internal.decoding.PlainTextDecoder
import dev.chuckest.internal.decoding.requestDecodeResponse
import dev.chuckest.internal.support.valueCaseInsensitive
import okio.Buffer
import okio.BufferedSink
import okio.Sink
import okio.Timeout
import okio.buffer
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import kotlin.math.min

/**
 * Bounded, non-invasive request-body capture (F007, F008, F024).
 *
 * Wraps the original [RequestBody] so that, during the single real network
 * write performed by OkHttp, bytes are tee'd into a bounded in-memory buffer
 * without re-reading the body. The body is therefore executed exactly once
 * (T-F007 "count writeTo calls"); `isOneShot`/`isDuplex` bodies are left
 * untouched (F008); capture is bounded by [maxContentLength] so large uploads
 * are never duplicated in RAM (F024); and the original bytes always reach the
 * server (server-received hash parity, T-F007).
 *
 * The truncated marker is appended to [Result.bodyText] the same way as the
 * pinned upstream (`--- Content truncated ---`).
 */
internal class RequestCapture private constructor(
    private val state: CaptureState,
    private val maxContentLength: Long,
    private val contentEncoding: String?,
    private val originalRequest: Request,
    private val bodyDecoders: List<BodyDecoder>,
    private val contentEncodingDecoders: List<ContentEncodingDecoder>,
    val request: Request,
) {
    /**
     * Finalizes the capture after the request body has been written to the
     * network. Reads the bounded captured bytes, decodes the text, and
     * reports the observed (actual sent) size and truncation flag.
     */
    fun finish(): Result {
        val raw = state.captured.readByteArray()
        val resolved = ContentDecoderChain.resolveContentEncoding(
            raw,
            contentEncoding,
            contentEncodingDecoders,
            maxContentLength,
        )
        val (text, isEncoded) = ContentDecoderChain.displayText(
            resolved = resolved,
            isRequest = true,
            request = originalRequest,
            response = requestDecodeResponse(originalRequest),
            bodyDecoders = bodyDecoders,
        )
        val observed = state.observed
        val truncated = observed > maxContentLength || resolved.truncated
        val finalText = if (truncated && text.isNotEmpty()) text + TRUNCATION_MARKER else text
        return Result(
            rawBytes = raw,
            bodyText = finalText,
            isEncoded = isEncoded,
            observedBytes = observed,
            truncated = truncated,
        )
    }

    /** Decoded/observed capture result. `rawBytes` holds the bounded raw capture. */
    data class Result(
        val rawBytes: ByteArray,
        val bodyText: String,
        val isEncoded: Boolean,
        val observedBytes: Long,
        val truncated: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Result) return false
            return rawBytes.contentEquals(other.rawBytes) &&
                bodyText == other.bodyText &&
                isEncoded == other.isEncoded &&
                observedBytes == other.observedBytes &&
                truncated == other.truncated
        }

        override fun hashCode(): Int {
            var result = rawBytes.contentHashCode()
            result = 31 * result + bodyText.hashCode()
            result = 31 * result + isEncoded.hashCode()
            result = 31 * result + observedBytes.hashCode()
            result = 31 * result + truncated.hashCode()
            return result
        }
    }

    private class CaptureState(val limit: Long) {
        val captured = Buffer()
        @Volatile var observed: Long = 0L
    }

    /**
     * Okio [Sink] that tees the body bytes to the real network [downstream]
     * while copying the first [CaptureState.limit] bytes into the bounded
     * capture buffer. All bytes are always forwarded to [downstream] (F007).
     */
    private class RequestTeeSink(
        private val downstream: BufferedSink,
        private val state: CaptureState,
    ) : Sink {
        override fun write(source: Buffer, byteCount: Long) {
            state.observed += byteCount
            val remaining = state.limit - state.captured.size
            if (remaining > 0L) {
                val toCopy = min(byteCount, remaining)
                if (toCopy > 0L) {
                    // Non-consuming copy of the first `toCopy` bytes so the
                    // downstream still receives the full body.
                    val sub = Buffer().also { source.peek().read(it, toCopy) }
                    state.captured.write(sub, toCopy)
                }
            }
            downstream.write(source, byteCount)
        }

        override fun flush() = downstream.flush()
        override fun close() = downstream.close()
        override fun timeout(): Timeout = downstream.timeout()
    }

    private class CapturingRequestBody(
        private val delegate: RequestBody,
        private val state: CaptureState,
    ) : RequestBody() {
        override fun contentType(): MediaType? = delegate.contentType()
        override fun contentLength(): Long = delegate.contentLength()
        override fun isOneShot(): Boolean = delegate.isOneShot()
        override fun isDuplex(): Boolean = delegate.isDuplex()
        override fun writeTo(sink: BufferedSink) {
            val tee = RequestTeeSink(sink, state).buffer()
            delegate.writeTo(tee)
            // Flush any bytes the delegate left buffered so the network sink
            // receives the complete body before the exchange closes the stream.
            tee.flush()
        }
    }

    companion object {
        const val TRUNCATION_MARKER = "\n\n--- Content truncated ---"

        /**
         * Builds a capture wrapper for [request]. Returns `null` when there is
         * nothing to capture: no body, `maxContentLength <= 0`, or a
         * one-shot/duplex body (F008) — the caller then proceeds with the
         * original request and records no body.
         */
        fun start(request: Request, maxContentLength: Long): RequestCapture? {
            return start(request, maxContentLength, emptyList(), emptyList())
        }

        /** Starts capture with explicitly registered display/content decoders. */
        fun start(
            request: Request,
            maxContentLength: Long,
            bodyDecoders: List<BodyDecoder>,
            contentEncodingDecoders: List<ContentEncodingDecoder>,
        ): RequestCapture? {
            if (maxContentLength <= 0L) return null
            val body = request.body ?: return null
            if (body.isOneShot() || body.isDuplex()) return null
            val state = CaptureState(maxContentLength)
            val wrappedBody = CapturingRequestBody(body, state)
            val wrappedRequest = request.newBuilder().method(request.method, wrappedBody).build()
            return RequestCapture(
                state = state,
                maxContentLength = maxContentLength,
                contentEncoding = request.headers.valueCaseInsensitive("Content-Encoding"),
                originalRequest = request,
                bodyDecoders = bodyDecoders,
                contentEncodingDecoders = contentEncodingDecoders,
                request = wrappedRequest,
            )
        }

        /**
         * Decodes captured bytes to display text using the declared charset
         * (UTF-8 fallback). Binary/undecodable content is reported as encoded
         * (F007). Delegates to [PlainTextDecoder], the charset/plaintext/binary
         * pipeline shared with response capture.
         */
        fun decodeBody(bytes: ByteArray, contentType: String?): Pair<String, Boolean> {
            return PlainTextDecoder.decode(bytes, contentType)
        }
    }
}
