package dev.chuckest.internal.capture

import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.Timeout
import okio.blackholeSink
import okio.buffer
import java.io.IOException
import kotlin.math.min

/**
 * Bounded tee [Source] for response-body capture (F009, F010, F012, F024).
 *
 * Wraps the original response [Source]: every byte is forwarded to the
 * consumer unchanged, while at most [limit] bytes are copied into a bounded
 * in-memory [captured] buffer. Bytes beyond [limit] are discarded — they are
 * never accumulated in a temp buffer (F024 memory bound).
 *
 * Finalization ([onFinalized]) fires exactly once — on EOF, on [close], or on
 * an upstream read error (F009). Repeated close and post-EOF reads are
 * no-ops for finalization. Exceptions thrown by [onFinalized] never propagate
 * to the caller (F012).
 */
internal class BoundedTeeSource(
    private val upstream: Source,
    private val limit: Long,
) : Source {

    private val lock = Any()
    private val captured = Buffer()
    private var observed = 0L
    private var finished = false
    private var sideFailed = false

    /**
     * Terminal finalization hook (F009). Invoked on the caller's thread when
     * the stream reaches EOF, is closed, or the upstream read fails. Must
     * tolerate being called from any thread.
     */
    @Volatile var onFinalized: (() -> Unit)? = null

    /**
     * Number of bytes actually read from the upstream (F010): the observed
     * source byte count. Never inflated by [limit]; for a partially-read body
     * it is smaller than the advertised Content-Length.
     */
    val observedBytes: Long
        get() = synchronized(lock) { observed }

    /** True once finalization has run (idempotent after the first call). */
    fun isFinished(): Boolean = synchronized(lock) { finished }

    /**
     * Snapshot of the bounded captured bytes (at most [limit]). Content is
     * stable once [isFinished] is true; reading it multiple times returns the
     * same data (non-consuming copy).
     */
    fun capturedBytes(): ByteArray = synchronized(lock) {
        val out = Buffer()
        captured.copyTo(out)
        out.readByteArray()
    }

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        val bytesRead: Long = try {
            upstream.read(sink, byteCount)
        } catch (t: IOException) {
            // Error-midstream: finalize once, then propagate the original
            // network exception unchanged to the caller (F012).
            finish()
            throw t
        }
        if (bytesRead == -1L) {
            finish()
            return -1L
        }
        teeIntoCapture(sink, bytesRead)
        return bytesRead
    }

    private fun teeIntoCapture(sink: Buffer, bytesRead: Long) {
        if (sideFailed) return
        try {
            synchronized(lock) {
                observed += bytesRead
                val remaining = limit - captured.size
                if (remaining > 0L) {
                    val toCopy = min(bytesRead, remaining)
                    // Copy the first `toCopy` bytes of the freshly-read chunk
                    // without consuming the consumer's buffer.
                    val offset = sink.size - bytesRead
                    sink.copyTo(captured, offset, toCopy)
                }
            }
        } catch (e: IOException) {
            // Capture-side write failure: stop capturing, but never disturb
            // the caller's stream (F012).
            sideFailed = true
        }
    }

    override fun close() {
        finish()
        upstream.close()
    }

    private fun finish() {
        val shouldCall: Boolean
        synchronized(lock) {
            if (finished) {
                shouldCall = false
            } else {
                finished = true
                shouldCall = true
            }
        }
        if (shouldCall) {
            try {
                onFinalized?.invoke()
            } catch (t: Throwable) {
                // F012: a finalization/capture failure must not propagate to
                // the host caller's stream.
            }
        }
    }

    override fun timeout(): Timeout = upstream.timeout()
}

/**
 * Opt-in drain wrapper (F011, `alwaysReadResponseBody`).
 *
 * When the caller closes the body without reading it fully, the remaining
 * bytes of a FINITE body are drained through the delegate (into a blackhole)
 * on close. An infinite stream is not promised to finish: the drain blocks
 * until the underlying stream ends or is canceled (documented boundary).
 * Drain failures are swallowed so they never affect the caller (F012).
 */
internal class DepletingSource(delegate: Source) : ForwardingSource(delegate) {

    private var shouldDeplete = true

    override fun read(sink: Buffer, byteCount: Long): Long = try {
        val bytesRead = super.read(sink, byteCount)
        if (bytesRead == -1L) shouldDeplete = false
        bytesRead
    } catch (e: IOException) {
        shouldDeplete = false
        throw e
    }

    override fun close() {
        if (shouldDeplete) {
            try {
                delegate.buffer().readAll(blackholeSink())
            } catch (e: IOException) {
                // Best-effort drain; the caller's bytes were already delivered.
            }
        }
        shouldDeplete = false
        super.close()
    }
}
