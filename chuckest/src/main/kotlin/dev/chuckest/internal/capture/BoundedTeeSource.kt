package dev.chuckest.internal.capture

import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.Timeout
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
    private val expectedLength: Long = -1L,
) : Source {

    private val lock = Any()
    private val captured = Buffer()
    private var observed = 0L
    private var finished = false
    private var partial = false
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

    val isPartial: Boolean get() = synchronized(lock) { partial }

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
            finish(partial = true)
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
        finish(partial = expectedLength < 0 || observedBytes < expectedLength)
        upstream.close()
    }

    private fun finish(partial: Boolean = false) {
        val shouldCall: Boolean
        synchronized(lock) {
            if (finished) {
                shouldCall = false
            } else {
                finished = true
                this.partial = partial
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

/** Best-effort close-time drain with independent byte and deadline budgets. */
internal class DepletingSource(
    delegate: Source,
    private val byteBudget: Long = DEFAULT_BYTE_BUDGET,
    private val timeBudgetNanos: Long = DEFAULT_TIME_BUDGET_NANOS,
) : ForwardingSource(delegate) {
    private var shouldDeplete = true
    private var closed = false

    override fun read(sink: Buffer, byteCount: Long): Long = try {
        super.read(sink, byteCount).also { if (it == -1L) shouldDeplete = false }
    } catch (e: IOException) {
        shouldDeplete = false
        throw e
    }

    override fun close() {
        if (closed) return
        closed = true
        val timeout = timeout()
        val hadDeadline = timeout.hasDeadline()
        val oldDeadline = if (hadDeadline) timeout.deadlineNanoTime() else 0L
        try {
            if (shouldDeplete && byteBudget > 0 && timeBudgetNanos > 0) {
                val deadline = System.nanoTime() + timeBudgetNanos
                timeout.deadlineNanoTime(if (hadDeadline) minOf(oldDeadline, deadline) else deadline)
                val discard = Buffer()
                var drained = 0L
                while (drained < byteBudget) {
                    timeout.throwIfReached()
                    if (System.nanoTime() >= deadline) break
                    val count = read(discard, minOf(8192L, byteBudget - drained))
                    if (count == -1L) break
                    if (count == 0L) break
                    drained += count
                    discard.skip(count)
                }
            }
        } catch (_: IOException) {
            // A timeout or truncated stream affects capture completeness, not the caller.
        } finally {
            if (hadDeadline) timeout.deadlineNanoTime(oldDeadline) else timeout.clearDeadline()
            shouldDeplete = false
            super.close()
        }
    }

    companion object {
        const val DEFAULT_BYTE_BUDGET = 1_048_576L
        const val DEFAULT_TIME_BUDGET_NANOS = 100_000_000L
    }
}
