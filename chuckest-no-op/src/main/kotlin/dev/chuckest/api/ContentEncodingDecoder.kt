package dev.chuckest.api

import java.io.IOException
import java.io.InputStream

/**
 * Content-Encoding decompression contract for inspector-owned captured bytes.
 *
 * No-op declaration: the release artifact exposes the same public contract as
 * the full implementation without capture, storage or decoding (F062).
 *
 * A [ContentEncodingDecoder] knows exactly one HTTP `Content-Encoding` value
 * ([encoding], for example `"br"`). It wraps the captured input stream and
 * returns a decompressed stream. It must never receive or close the caller's
 * live network stream. Registration is explicit; there is no `ServiceLoader`,
 * reflection or auto-discovery.
 */
public interface ContentEncodingDecoder {
    /** Lower-case `Content-Encoding` value this decoder handles, e.g. `"br"`. */
    public val encoding: String

    /**
     * Wraps [capturedInput] and returns the decompressed stream.
     *
     * The caller closes the returned stream; implementations need not consume
     * it eagerly. [IOException] signals a corrupted or truncated payload.
     */
    @Throws(IOException::class)
    public fun decode(capturedInput: InputStream): InputStream
}
