package dev.chuckest.api

import okhttp3.Request
import okhttp3.Response
import okio.ByteString
import java.io.IOException

/**
 * Custom display decoding for an already decompressed, bounded captured body.
 *
 * No-op declaration: the release artifact exposes the same public contract as
 * the full implementation without capture, storage or decoding (F062).
 *
 * The input is immutable and size-bounded. Decoders must not perform I/O,
 * network access or external fetches.
 */
public interface BodyDecoder {
    /** Decodes a request body for display; return null when not applicable. */
    @Throws(IOException::class)
    public fun decodeRequest(request: Request, body: ByteString): String?

    /** Decodes a response body for display; return null when not applicable. */
    @Throws(IOException::class)
    public fun decodeResponse(response: Response, body: ByteString): String?
}
