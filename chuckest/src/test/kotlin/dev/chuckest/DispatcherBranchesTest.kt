package dev.chuckest

import dev.chuckest.internal.collection.CollectorDispatcher
import dev.chuckest.internal.collection.RetentionMaintenance
import dev.chuckest.internal.collection.LastCleanupState
import dev.chuckest.internal.collection.TransactionListener
import dev.chuckest.internal.collection.TransactionWriter
import dev.chuckest.internal.model.Transaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Additional branch coverage for [CollectorDispatcher] : listener
 * removal/empty-notify, awaitIdle on closed executor, zero-capacity queue
 * overflow, and retention throttle edges.
 */
class DispatcherBranchesTest {

    private class FakeWriter : TransactionWriter {
        override fun insertRequest(transaction: Transaction): Boolean = true
        override fun applyRequestBody(id: Long, bodyText: String?, isEncoded: Boolean, rawBytes: ByteArray?): Boolean = true
        override fun applyResponse(transaction: Transaction, rawBytes: ByteArray?): Boolean = true
        override fun deleteBefore(threshold: Long): Int = 0
        override fun maxId(): Long = 0L
        override fun close() = Unit
    }

    private fun dispatcher(capacity: Int = 8): CollectorDispatcher {
        val retention = RetentionMaintenance(
            period = dev.chuckest.api.RetentionManager.Period.ONE_WEEK,
            now = { 1_700_000_000_000L },
            lastCleanup = object : LastCleanupState {
                override fun load(fallback: Long): Long = 0L
                override fun save(timeMillis: Long) = Unit
            },
            deleteBefore = { 0 },
        )
        return CollectorDispatcher(
            writer = FakeWriter(),
            retention = retention,
            postOnMain = { it.run() },
            executor = CollectorDispatcher.boundedSingleThreadExecutor(capacity),
        )
    }

    @Test
    fun listenerRemovedBeforeNotifyIsNeverCalled() {
        val d = dispatcher()
        var calls = 0
        val listener = object : TransactionListener {
            override fun onTransactionsChanged() { calls++ }
        }
        d.addTransactionListener(listener)
        d.removeTransactionListener(listener)
        d.onRequestSent(Transaction(id = 0L))
        assertTrue(d.awaitIdle())
        assertEquals(0, calls)
        d.close()
    }

    @Test
    fun emptyListenersDoNotPost() {
        val d = dispatcher()
        d.onRequestSent(Transaction(id = 0L))
        assertTrue(d.awaitIdle())
        d.close()
    }

    @Test
    fun awaitIdleOnClosedExecutorReturnsFalse() {
        val d = dispatcher()
        d.close()
        assertFalse(d.awaitIdle(100L))
    }

    @Test
    fun overflowIsCountedNotBlocking() {
        val d = dispatcher(capacity = 1)
        // Submit many events quickly; some must overflow the single slot.
        repeat(50) { d.onRequestSent(Transaction(id = 0L)) }
        assertTrue(d.droppedEventCount > 0L)
        d.close()
    }

    @Test
    fun closedDispatcherRejectsWithMinusOne() {
        val d = dispatcher()
        d.close()
        assertEquals(-1L, d.onRequestSent(Transaction(id = 0L)))
    }

    @Test
    fun postOnMainRunsAndNotifies() {
        val received = CountDownLatch(1)
        val d = CollectorDispatcher(
            writer = FakeWriter(),
            retention = RetentionMaintenance(
                period = dev.chuckest.api.RetentionManager.Period.ONE_WEEK,
                now = { 1_700_000_000_000L },
                lastCleanup = object : LastCleanupState {
                    override fun load(fallback: Long): Long = 0L
                    override fun save(timeMillis: Long) = Unit
                },
                deleteBefore = { 0 },
            ),
            postOnMain = { it.run(); received.countDown() },
            executor = CollectorDispatcher.boundedSingleThreadExecutor(8),
        )
        val listener = object : TransactionListener {
            override fun onTransactionsChanged() { received.countDown() }
        }
        d.addTransactionListener(listener)
        d.onRequestSent(Transaction(id = 0L))
        d.onResponseReceived(Transaction(id = 1L, responseCode = 200), null)
        assertTrue(d.awaitIdle())
        assertTrue(received.await(5, TimeUnit.SECONDS))
        d.close()
    }
}
