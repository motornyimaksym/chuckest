package dev.chuckest.internal.collection

import dev.chuckest.internal.model.Transaction
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Invalidation contract for the inspector UI.
 *
 * A listener is invoked on the main Looper after every committed storage
 * change (insert, terminal update, retention or delete pass). The callback
 * carries no transaction data: the UI re-reads immutable projections from
 * the store, so the dispatcher never holds an Activity or a destroyed
 * listener's view tree (ARCHITECTURE: main-`Handler` callbacks, lifecycle
 * unsubscribe).
 */
internal interface TransactionListener {
    fun onTransactionsChanged()
}

/**
 * Serialized capture writer (F023, F026).
 *
 * The interceptor calls [onRequestSent] and [onResponseReceived] from any
 * thread; both methods are cheap and never block the network call. All
 * storage work runs on one bounded single-thread queue, so
 *
 * - the insert for a logical id always precedes its terminal update;
 * - logical ids are assigned in-memory before any SQLite interaction, so
 * they never race with the asynchronous row id (ARCHITECTURE);
 * - a late or duplicate event cannot overwrite a terminal row (terminal
 * transitions are enforced in the writer).
 *
 * Overflow policy: when the bounded queue is
 * full the event is dropped and counted ([droppedEventCount]) — capture is
 * marked incomplete, the host network call is never blocked. Storage
 * failures never escape to the caller (F012); they are counted in
 * [captureFailureCount].
 *
 * Retention runs opportunistically after each committed event; the
 * clock and the last-cleanup state are injected for deterministic tests.
 */
internal class CollectorDispatcher(
    private val writer: TransactionWriter,
    private val retention: RetentionMaintenance,
    private val postOnMain: (Runnable) -> Unit,
    executor: Executor,
    private val idSequence: AtomicLong = AtomicLong(writer.maxId()),
) {
    private val executor = executor
    private val droppedEvents = AtomicLong(0)
    private val captureFailures = AtomicLong(0)
    private val listeners = CopyOnWriteArraySet<TransactionListener>()
    @Volatile private var closed = false

    /**
     * Request-phase event. Assigns a logical id when [transaction.id] is 0
     * and queues the request insert. Must be called before the response
     * event for the same transaction.
     *
     * @return the logical id that identifies this capture; pass it back in
     * [onResponseReceived].
     */
    fun onRequestSent(transaction: Transaction): Long {
        if (closed) return -1L
        val withId = if (transaction.id == 0L) transaction.copy(id = idSequence.incrementAndGet())
        else transaction
        submit {
            if (!runQuietly { writer.insertRequest(withId) }) return@submit
            retention.doMaintenance()
            notifyListeners()
        }
        return withId.id
    }

    /**
     * Request-body capture event (F007). Queued between [onRequestSent]
     * and [onResponseReceived] for the same id, so the writer applies the
     * request-side body update before the terminal response transition. A
     * capture event without a committed request row is dropped (parity with
     * the upstream update-matching-zero-rows).
     */
    fun onRequestBodyCaptured(
        id: Long,
        bodyText: String?,
        isEncoded: Boolean,
        rawBytes: ByteArray?,
    ) {
        if (closed) return
        if (id == 0L) {
            captureFailures.incrementAndGet()
            return
        }
        submit {
            if (!runQuietly { writer.applyRequestBody(id, bodyText, isEncoded, rawBytes) }) return@submit
            retention.doMaintenance()
            notifyListeners()
        }
    }

    /**
     * Terminal event (response or error). The writer enforces the terminal
     * transition; a response event without a committed request row is
     * dropped (parity with the upstream update-matching-zero-rows).
     *
     * [rawBytes] (F010/F024) is the bounded raw capture of the response
     * body; it is persisted as the response payload file together with the
     * terminal update.
     */
    fun onResponseReceived(transaction: Transaction, rawBytes: ByteArray? = null) {
        if (closed) return
        if (transaction.id == 0L) {
            // No request event was committed for this id: nothing to update.
            captureFailures.incrementAndGet()
            return
        }
        submit {
            if (!runQuietly { writer.applyResponse(transaction, rawBytes) }) return@submit
            retention.doMaintenance()
            notifyListeners()
        }
    }

    fun addTransactionListener(listener: TransactionListener) {
        listeners.add(listener)
    }

    fun removeTransactionListener(listener: TransactionListener) {
        listeners.remove(listener)
    }

    /** Drops queued work and closes the writer; the dispatcher is one-shot. */
    fun close() {
        if (closed) return
        closed = true
        (executor as? ExecutorService)?.let {
            it.shutdown()
            if (!it.awaitTermination(5, TimeUnit.SECONDS)) it.shutdownNow()
        }
        runQuietly { writer.close() }
    }

    /**
     * Blocks until the queue is drained (tests). Returns `false` when the
     * barrier did not finish within the timeout.
     */
    fun awaitIdle(timeout: Long = 10_000L): Boolean {
        val latch = CountDownLatch(1)
        val submitted = try {
            executor.execute { latch.countDown() }
            true
        } catch (t: Throwable) {
            latch.countDown()
            false
        }
        return submitted && latch.await(timeout, TimeUnit.MILLISECONDS)
    }

    val droppedEventCount: Long get() = droppedEvents.get()

    val captureFailureCount: Long get() = captureFailures.get()

    private fun submit(block: () -> Unit) {
        try {
            executor.execute {
                try {
                    block()
                } catch (t: Throwable) {
                    // Capture failure must never reach the network caller (F012).
                    captureFailures.incrementAndGet()
                }
            }
        } catch (t: Throwable) {
            // RejectedExecution or a closed executor: bounded-queue overflow.
            droppedEvents.incrementAndGet()
        }
    }

    private fun runQuietly(block: () -> Unit): Boolean =
        try {
            block()
            true
        } catch (t: Throwable) {
            captureFailures.incrementAndGet()
            false
        }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        postOnMain {
            val current = listeners.toList()
            current.forEach { it.onTransactionsChanged() }
        }
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY: Int = 256

        /**
         * Single writer thread, finite queue; overflow throws
         * [java.util.concurrent.RejectedExecutionException] (AbortPolicy),
         * which the dispatcher counts as a dropped event instead of blocking
         * the caller.
         */
        fun boundedSingleThreadExecutor(capacity: Int): ThreadPoolExecutor =
            ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(capacity),
                ThreadFactory { r -> Thread(r, "chuckest-storage").apply { isDaemon = true } },
            )
    }
}
