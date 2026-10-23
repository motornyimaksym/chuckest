package dev.chuckest

import dev.chuckest.api.RetentionManager
import dev.chuckest.internal.collection.CollectorDispatcher
import dev.chuckest.internal.collection.LastCleanupState
import dev.chuckest.internal.collection.RetentionMaintenance
import dev.chuckest.internal.collection.TransactionListener
import dev.chuckest.internal.collection.TransactionWriter
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.model.Transaction.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * deterministic JVM tests for the serialized capture dispatcher
 * (T-F023, T-F026): event ordering, logical-id assignment, terminal
 * transitions, overflow counting, storage-failure containment and main-Looper
 * listener delivery. Runs on a fake writer, so no Android runtime is needed.
 */
class CollectorDispatcherTest {

    /**
     * Fake [TransactionWriter] that records every operation in order,
     * emulates terminal-state transitions, and can inject storage failures
     * or block the worker thread (bounded-queue overflow test).
     */
    private class FakeWriter : TransactionWriter {
        val events = ConcurrentLinkedQueue<String>()
        private val status = ConcurrentHashMap<Long, Status>()

        @Volatile var maxIdValue: Long = 0L
        @Volatile var blockInsertGate: CountDownLatch? = null
        @Volatile var blockInsertRelease: CountDownLatch? = null
        @Volatile var failNextInserts = 0

        override fun insertRequest(transaction: Transaction): Boolean {
            blockInsertGate?.let { gate ->
                assertTrue("insert blocked too long", gate.await(10, TimeUnit.SECONDS))
                blockInsertRelease?.countDown()
            }
            if (failNextInserts > 0) {
                failNextInserts--
                throw RuntimeException("simulated storage failure")
            }
            if (status[transaction.id] != null && status[transaction.id] != Status.Requested) {
                events.add("insert-rejected-terminal:${transaction.id}")
                return false
            }
            status[transaction.id] = Status.Requested
            events.add("insert:${transaction.id}")
            return true
        }

        override fun applyRequestBody(
            id: Long,
            bodyText: String?,
            isEncoded: Boolean,
            rawBytes: ByteArray?,
        ): Boolean {
            if (status[id] != Status.Requested) {
                events.add("body-rejected-terminal:$id")
                return false
            }
            events.add("body:$id")
            return true
        }

        override fun applyResponse(transaction: Transaction, rawBytes: ByteArray?): Boolean {
            if (status[transaction.id] != Status.Requested) {
                events.add("response-dropped:${transaction.id}")
                return false
            }
            status[transaction.id] = if (transaction.error != null) Status.Failed else Status.Complete
            events.add("response:${transaction.id}")
            return true
        }

        override fun deleteBefore(threshold: Long): Int {
            events.add("deleteBefore:$threshold")
            return 0
        }

        override fun maxId(): Long = maxIdValue

        override fun close() {
            events.add("close")
        }
    }

    private class MemLastCleanup : LastCleanupState {
        @Volatile var persisted: Long = 0L
        override fun load(fallback: Long): Long = if (persisted == 0L) fallback else persisted
        override fun save(timeMillis: Long) { persisted = timeMillis }
    }

    private fun transaction(id: Long = 0L, code: Int? = null, error: String? = null): Transaction =
        Transaction(
            id = id,
            requestDate = 1_700_000_000_000L,
            method = "GET",
            url = "https://example.invalid/path",
            host = "example.invalid",
            path = "/path",
            scheme = "https",
            responseCode = code,
            error = error,
        )

    private fun retentionNow(clockValue: Long = 1_700_000_000_000L, recordDelete: ((Long) -> Unit)? = null): RetentionMaintenance {
        val state = MemLastCleanup().also { it.persisted = clockValue - 3L * 3_600_000L }
        return RetentionMaintenance(
            period = RetentionManager.Period.ONE_WEEK,
            now = { clockValue },
            lastCleanup = state,
            deleteBefore = { threshold -> recordDelete?.invoke(threshold); 0 },
        )
    }

    private fun dispatcher(
        writer: FakeWriter,
        postOnMain: (Runnable) -> Unit = {},
        capacity: Int = CollectorDispatcher.DEFAULT_QUEUE_CAPACITY,
        retention: RetentionMaintenance = retentionNow(),
    ): CollectorDispatcher =
        CollectorDispatcher(
            writer = writer,
            retention = retention,
            postOnMain = postOnMain,
            executor = CollectorDispatcher.boundedSingleThreadExecutor(capacity),
        )

    /** Event list without the terminal "close" marker. */
    private fun ops(writer: FakeWriter): List<String> = writer.events.filterTo(mutableListOf(), { it != "close" })

    /** Waits for the queue to drain; retrying because the barrier task itself can be rejected while the queue is momentarily full. */
    private fun waitForIdle(d: CollectorDispatcher): Boolean {
        repeat(50) {
            if (d.awaitIdle()) return true
            Thread.sleep(100)
        }
        return false
    }

    @Test
    fun requestIdsAreAssignedInMemoryAndSequential() {
        val writer = FakeWriter().also { it.maxIdValue = 5L }
        val d = dispatcher(writer)
        val first = d.onRequestSent(transaction())
        val second = d.onRequestSent(transaction())
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(6L, first)
        assertEquals(7L, second)
        assertEquals(listOf("insert:6", "insert:7"), ops(writer))
    }

    @Test
    fun requestInsertAlwaysPrecedesResponseUpdate() {
        val writer = FakeWriter()
        val d = dispatcher(writer)
        val id = d.onRequestSent(transaction())
        d.onResponseReceived(transaction(id = id, code = 200))
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(listOf("insert:$id", "response:$id"), ops(writer))
    }

    @Test
    fun duplicateRequestOnPendingRowIsAllowedAndRefreshesRequestSide() {
        val writer = FakeWriter()
        val d = dispatcher(writer)
        val id = d.onRequestSent(transaction())
        d.onRequestSent(transaction(id = id))
        d.onResponseReceived(transaction(id = id, code = 200))
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(
            listOf("insert:$id", "insert:$id", "response:$id"),
            ops(writer),
        )
        assertEquals(0L, d.captureFailureCount)
    }

    @Test
    fun requestEventAfterTerminalRowIsDroppedSilently() {
        val writer = FakeWriter()
        val d = dispatcher(writer)
        val id = d.onRequestSent(transaction())
        d.onResponseReceived(transaction(id = id, code = 200))
        assertTrue(waitForIdle(d))
        d.onRequestSent(transaction(id = id))
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(
            listOf("insert:$id", "response:$id", "insert-rejected-terminal:$id"),
            ops(writer),
        )
        assertEquals(0L, d.captureFailureCount)
        assertEquals(0L, d.droppedEventCount)
    }

    @Test
    fun lateDuplicateResponseAfterTerminalRowIsDroppedSilently() {
        val writer = FakeWriter()
        val d = dispatcher(writer)
        val id = d.onRequestSent(transaction())
        d.onResponseReceived(transaction(id = id, code = 200))
        d.onResponseReceived(transaction(id = id, code = 500))
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(
            listOf("insert:$id", "response:$id", "response-dropped:$id"),
            ops(writer),
        )
        assertEquals(0L, d.captureFailureCount)
    }

    @Test
    fun responseWithoutCommittedRequestIdIsDroppedAndCounted() {
        val writer = FakeWriter()
        val d = dispatcher(writer)
        d.onResponseReceived(transaction(id = 0L, code = 200))
        assertEquals(1L, d.captureFailureCount)
        assertTrue(waitForIdle(d))
        d.close()
        assertTrue("no writer calls expected for an orphan response", ops(writer).isEmpty())
    }

    @Test
    fun storageExceptionIsCountedAndNeverEscapesToCaller() {
        val writer = FakeWriter().also { it.failNextInserts = 1 }
        val d = dispatcher(writer)
        var thrown: Throwable? = null
        try {
            d.onRequestSent(transaction())
        } catch (t: Throwable) {
            thrown = t
        }
        assertNull("capture failure must never reach the caller", thrown)
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(1L, d.captureFailureCount)
    }

    @Test
    fun queueOverflowDropsEventsInsteadOfBlockingCaller() {
        val writer = FakeWriter()
        val gate = CountDownLatch(1)
        val released = CountDownLatch(1)
        writer.blockInsertGate = gate
        writer.blockInsertRelease = released
        val d = dispatcher(writer, capacity = 1)
        val count = 5
        (1..count).forEach { d.onRequestSent(transaction()) }
        // worker runs event 1 (blocked on gate), queue holds event 2,
        // the remaining 3 events are rejected by AbortPolicy.
        assertEquals(3L, d.droppedEventCount)
        gate.countDown()
        assertTrue(released.await(10, TimeUnit.SECONDS))
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(count - 3, writer.events.count { it.startsWith("insert:") })
    }

    @Test
    fun listenersAreDeliveredThroughMainHookOnlyAfterCommit() {
        val writer = FakeWriter()
        val mainQueue = ConcurrentLinkedQueue<Runnable>()
        val calls = AtomicInteger(0)
        val d = dispatcher(writer, postOnMain = { mainQueue.add(it) })
        val listener = object : TransactionListener {
            override fun onTransactionsChanged() {
                calls.incrementAndGet()
            }
        }
        d.addTransactionListener(listener)
        val id = d.onRequestSent(transaction())
        d.onResponseReceived(transaction(id = id, code = 200))
        assertTrue(waitForIdle(d))
        assertEquals(
            "listener must not fire before the main-hook callback runs",
            0,
            calls.get(),
        )
        while (mainQueue.isNotEmpty()) mainQueue.poll().run()
        assertEquals(2, calls.get())
        d.removeTransactionListener(listener)
        d.onRequestSent(transaction())
        assertTrue(waitForIdle(d))
        while (mainQueue.isNotEmpty()) mainQueue.poll().run()
        assertEquals(2, calls.get())
        d.close()
    }

    @Test
    fun retentionRunsOnceAfterCommittedEventWithinThrottleWindow() {
        val writer = FakeWriter()
        val cleanups = mutableListOf<Long>()
        val clockValue = 1_700_000_000_000L
        val d = dispatcher(writer, retention = retentionNow(clockValue, recordDelete = { cleanups.add(it) }))
        val id = d.onRequestSent(transaction())
        d.onResponseReceived(transaction(id = id, code = 200))
        assertTrue(waitForIdle(d))
        d.close()
        // ONE_WEEK period with a 3 h old persisted cleanup: the request insert
        // triggers one cleanup; the response event is throttled (same clock).
        assertEquals(1, cleanups.size)
        assertEquals(clockValue - 7L * 24L * 3_600_000L, cleanups[0])
    }

    @Test
    fun closedDispatcherRejectsNewEvents() {
        val writer = FakeWriter()
        val d = dispatcher(writer)
        d.close()
        assertEquals(-1L, d.onRequestSent(transaction()))
        d.onResponseReceived(transaction())
        assertEquals(listOf("close"), writer.events.toList())
    }

    @Test
    fun logicalIdSeedingContinuesFromMaxId() {
        val writer = FakeWriter().also { it.maxIdValue = 41L }
        val d = dispatcher(writer)
        val id = d.onRequestSent(transaction())
        assertTrue(waitForIdle(d))
        d.close()
        assertEquals(42L, id)
    }
}
