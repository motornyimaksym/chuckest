package dev.chuckest.api

import okhttp3.Request
import okhttp3.Response
import okio.ByteString
import java.io.IOException

/**
 * Custom display decoding for an already decompressed, bounded captured body.
 *
 * Implementations receive the inspector-owned capture (content encoding
 * already resolved to raw bytes) and may return a display [String] or `null`
 * when the body is not decodable for this decoder. Returning `null` is not an
 * error: the next registered decoder and the built-in text fallback still run.
 * Throwing [IOException] also falls through to the next decoder; other
 * exceptions propagate to the capture pipeline, which must not turn them into
 * network failures for the caller (F012, F016).
 *
 * The input is immutable and size-bounded. Decoders must not perform I/O,
 * network access or external fetches, and must respect the budget documented
 * in [docs/PUBLIC_API.md](../../../docs/PUBLIC_API.md).
 */
public interface BodyDecoder {
    /** Decodes a request body for display; return null when not applicable. */
    @Throws(IOException::class)
    public fun decodeRequest(request: Request, body: ByteString): String?

    /** Decodes a response body for display; return null when not applicable. */
    @Throws(IOException::class)
    public fun decodeResponse(response: Response, body: ByteString): String?
}
