package dev.chuckest.internal.decoding

import dev.chuckest.api.BodyDecoder
import dev.chuckest.api.ContentEncodingDecoder
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.Source
import okio.buffer
import okio.gzip
import java.io.IOException
import java.io.InputStream
import java.util.Locale

internal data class ResolvedBody(
    val bytes: ByteArray,
    val supported: Boolean,
    val truncated: Boolean,
    val failed: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResolvedBody) return false
        return bytes.contentEquals(other.bytes) &&
            supported == other.supported &&
            truncated == other.truncated &&
            failed == other.failed
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + supported.hashCode()
        result = 31 * result + truncated.hashCode()
        result = 31 * result + failed.hashCode()
        return result
    }
}

/** Content-encoding resolution and custom display-decoder chain. */
internal object ContentDecoderChain {
    fun resolveContentEncoding(
        raw: ByteArray,
        contentEncoding: String?,
        decoders: List<ContentEncodingDecoder>,
        outputBudget: Long,
    ): ResolvedBody {
        val encoding = contentEncoding?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (raw.isEmpty() || encoding.isEmpty() || encoding == "identity") {
            return ResolvedBody(raw, supported = true, truncated = false, failed = false)
        }
        if (encoding.contains(',')) {
            return ResolvedBody(raw, supported = false, truncated = false, failed = false)
        }

        return when (encoding) {
            "gzip" -> try {
                val rawSource: Source = Buffer().write(raw)
                rawSource.gzip().buffer().use { decoded ->
                    val (bytes, truncated) = readBounded(decoded.inputStream(), outputBudget)
                    ResolvedBody(bytes, supported = true, truncated = truncated, failed = false)
                }
            } catch (_: IOException) {
                ResolvedBody(raw, supported = false, truncated = false, failed = true)
            }

            else -> {
                val decoder = decoders.firstOrNull { it.encoding.equals(encoding, ignoreCase = true) }
                    ?: return ResolvedBody(raw, supported = false, truncated = false, failed = false)
                try {
                    val source = Buffer().write(raw).inputStream()
                    source.use { capturedInput ->
                        decoder.decode(capturedInput).use { decoded ->
                            val (bytes, truncated) = readBounded(decoded, outputBudget)
                            ResolvedBody(bytes, supported = true, truncated = truncated, failed = false)
                        }
                    }
                } catch (_: Throwable) {
                    ResolvedBody(raw, supported = false, truncated = false, failed = true)
                }
            }
        }
    }

    fun displayText(
        resolved: ResolvedBody,
        isRequest: Boolean,
        request: Request,
        response: Response,
        bodyDecoders: List<BodyDecoder>,
    ): Pair<String, Boolean> {
        val body = Buffer().write(resolved.bytes).readByteString()
        for (decoder in bodyDecoders) {
            val text = try {
                if (isRequest) decoder.decodeRequest(request, body) else decoder.decodeResponse(response, body)
            } catch (_: Throwable) {
                null
            }
            if (text != null) return text to false
        }

        if (!resolved.supported) return "" to true
        val contentType = if (isRequest) {
            request.body?.contentType()?.toString()
        } else {
            response.header("Content-Type") ?: response.body?.contentType()?.toString()
        }
        return PlainTextDecoder.decode(resolved.bytes, contentType)
    }

    private fun readBounded(input: InputStream, outputBudget: Long): Pair<ByteArray, Boolean> {
        val budget = outputBudget.coerceAtLeast(0L)
        val output = Buffer()
        val chunk = ByteArray(8192)
        var truncated = false

        while (true) {
            val remaining = budget - output.size
            if (remaining <= 0L) {
                // A single-byte probe distinguishes exact-budget EOF from
                // output that was cut off. It never retains bytes past budget.
                truncated = input.read() != -1
                break
            }

            val count = input.read(chunk, 0, minOf(chunk.size.toLong(), remaining).toInt())
            when {
                count < 0 -> break
                count == 0 -> {
                    val value = input.read()
                    if (value < 0) break
                    output.writeByte(value)
                }
                else -> output.write(chunk, 0, count)
            }
        }

        return output.readByteArray() to truncated
    }
}

/** Request-side decoder API requires a response argument even though it is unused. */
internal fun requestDecodeResponse(request: Request): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("")
        .build()
