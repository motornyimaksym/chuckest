package dev.chuckest.brotli

import dev.chuckest.api.ContentEncodingDecoder
import java.io.InputStream
import org.brotli.dec.BrotliInputStream

/**
 * Opt-in Brotli content-encoding decoder (F015).
 *
 * A thin adapter over the pinned `org.brotli:dec` (0.1.2) codec: it only
 * wraps the inspector-owned captured input and delegates decompression. The
 * rest of the F014/F015/F024 contract is enforced by the core capture
 * pipeline, not by this class:
 *
 * - **Semantic match** — the core chain matches `Content-Encoding` values
 * case-insensitively; `br` (in any letter case) routes here when this
 * decoder is explicitly registered. Presence of this module on the
 * classpath alone does nothing: registration via
 * [dev.chuckest.api.ChuckestInterceptor.Builder.addContentEncodingDecoder]
 * is the only switch (no ServiceLoader, reflection or ContentProvider).
 * - **Malformed/truncated input** — the codec surfaces a
 * [java.io.IOException] while reading; the core pipeline records the
 * explicit unsupported/failed state (raw bytes preserved, body flagged
 * encoded) and never turns it into a network failure.
 * - **Empty input** — the codec reports an [java.io.IOException]; the core
 * pipeline additionally short-circuits an empty raw capture to the
 * passthrough state before any decoder runs.
 * - **Bounded decoded output** — the core pipeline reads the returned
 * stream with the capture budget (F024), so a tiny compressed payload
 * cannot expand without limit; this decoder is safe to read partially.
 * - **Caller isolation** — the caller's response stream and wire bytes are
 * never touched; this decoder only ever receives a captured copy and
 * returns its own stream, which the pipeline closes.
 */
public class BrotliDecoder : ContentEncodingDecoder {
    override val encoding: String = "br"

    override fun decode(capturedInput: InputStream): InputStream =
        BrotliInputStream(capturedInput)
}
