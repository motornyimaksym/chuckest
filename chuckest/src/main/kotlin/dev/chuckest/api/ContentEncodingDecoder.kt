package dev.chuckest.api

import java.io.IOException
import java.io.InputStream

/**
 * Content-Encoding decompression contract for inspector-owned captured bytes.
 *
 * A [ContentEncodingDecoder] knows exactly one HTTP `Content-Encoding` value
 * ([encoding], for example `"br"`). It wraps the captured input stream and
 * returns a decompressed stream. It must never receive or close the caller's
 * live network stream: the capture pipeline owns the returned stream, applies
 * the decoded-output budget and records truncation or failure (F014/F015,
 * F024). Unknown or composed encodings are not decomposed by guesswork; they
 * produce an explicit unsupported state instead.
 *
 * Registration is explicit via [ChuckestInterceptor.Builder.addContentEncodingDecoder].
 * There is no `ServiceLoader`, reflection or auto-discovery, and the core
 * library has no dependency on any concrete decoder (Brotli is the optional
 * `chuckest-brotli` module).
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
