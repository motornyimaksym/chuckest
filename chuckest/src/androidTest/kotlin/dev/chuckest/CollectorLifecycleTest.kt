package dev.chuckest

import android.database.sqlite.SQLiteDatabase

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.RetentionManager
import dev.chuckest.internal.collection.TransactionListener
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.model.Transaction.Status
import dev.chuckest.internal.storage.InspectorDatabase
import dev.chuckest.internal.storage.TransactionStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * device tests for the collector lifecycle (F023, F026, F027, F030, F031).
 *
 * Exercises the real [ChuckestCollector] on a real device/emulator: logical-id
 * assignment and sequencing, terminal transitions, process-reopen semantics
 * (a partial record must never read as completed), main-Looper listener
 * delivery and opportunistic retention. JVM stubs cannot prove any of these
 * (SQLite, SharedPreferences, Looper are all platform behavior).
 */
@RunWith(AndroidJUnit4::class)
class CollectorLifecycleTest {

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val retentionPrefs: android.content.SharedPreferences
        get() = app.getSharedPreferences("chuckest_retention", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        // Hermetic: wipe the database, payloads and the persisted cleanup state.
        SQLiteDatabase.deleteDatabase(dev.chuckest.internal.storage.StoragePaths.database(app))
        dev.chuckest.internal.storage.StoragePaths.payloads(app).deleteRecursively()
        retentionPrefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        SQLiteDatabase.deleteDatabase(dev.chuckest.internal.storage.StoragePaths.database(app))
        dev.chuckest.internal.storage.StoragePaths.payloads(app).deleteRecursively()
        retentionPrefs.edit().clear().commit()
    }

    private fun transaction(
        id: Long = 0L,
        requestDate: Long = System.currentTimeMillis(),
        responseDate: Long? = null,
        tookMs: Long? = null,
        method: String = "GET",
        path: String = "/path",
        responseCode: Int? = null,
        responseMessage: String? = null,
        error: String? = null,
    ): Transaction =
        Transaction(
            id = id,
            requestDate = requestDate,
            responseDate = responseDate,
            tookMs = tookMs,
            method = method,
            url = "https://example.invalid$path",
            host = "example.invalid",
            path = path,
            scheme = "https",
            responseCode = responseCode,
            responseMessage = responseMessage,
            error = error,
        )

    private fun peek(id: Long): Transaction? = TransactionStore(app).let { store ->
        try {
            store.getById(id)
        } finally {
            store.close()
        }
    }

    @Test
    fun constructionHasNoStorageSideEffectsUntilFirstEvent() {
        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        assertFalse(
            "construction must not open the database (lazy dispatcher)",
            dev.chuckest.internal.storage.StoragePaths.database(app).exists(),
        )
        collector.close()
    }

    @Test
    fun requestThenResponsePersistsRequestedThenCompleteStates() {
        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val id = collector.onRequestSent(transaction())
        assertTrue(id > 0)
        // The insert is queued on the dispatcher; await idle before peeking.
        assertTrue(collector.dispatcher.awaitIdle())
        assertEquals(Status.Requested, peek(id)!!.status)

        collector.onResponseReceived(transaction(id = id, responseDate = 1_700_000_200L, tookMs = 150L, responseCode = 201, responseMessage = "Created"))
        assertTrue(collector.dispatcher.awaitIdle())
        collector.close()

        val row = peek(id)
        assertNotNull(row)
        assertEquals(Status.Complete, row!!.status)
        assertEquals(201, row.responseCode)
        assertEquals("Created", row.responseMessage)
    }

    @Test
    fun failedResponsePersistsFailedNotComplete() {
        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val id = collector.onRequestSent(transaction())
        collector.onResponseReceived(transaction(id = id, error = "java.net.SocketTimeoutException"))
        assertTrue(collector.dispatcher.awaitIdle())
        collector.close()
        assertEquals(Status.Failed, peek(id)!!.status)
    }

    @Test
    fun lateDuplicateEventsCannotOverwriteTerminalRow() {
        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val id = collector.onRequestSent(transaction(path = "/original", responseCode = null))
        collector.onResponseReceived(
            transaction(id = id, responseDate = 1_700_000_200L, tookMs = 50L, responseCode = 200, responseMessage = "OK"),
        )
        assertTrue(collector.dispatcher.awaitIdle())
        val terminal = peek(id)!!

        // A late duplicate response with a different payload must not change
        // the committed terminal state (F026).
        collector.onResponseReceived(
            transaction(id = id, responseDate = 1_700_000_900L, tookMs = 900L, responseCode = 500, responseMessage = "Late"),
        )
        collector.onRequestSent(transaction(id = id, path = "/late"))
        assertTrue(collector.dispatcher.awaitIdle())
        collector.close()

        assertEquals(terminal, peek(id))
        assertEquals(200, peek(id)!!.responseCode)
    }

    @Test
    fun orphanResponseWithoutRequestIsDroppedAndCounted() {
        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        collector.onResponseReceived(transaction(id = 0L, responseCode = 200))
        assertTrue(collector.dispatcher.awaitIdle())
        assertEquals(1L, collector.dispatcher.captureFailureCount)
        val rows = TransactionStore(app).let { store ->
            try {
                store.getAll().size
            } finally {
                store.close()
            }
        }
        assertEquals(0, rows)
        collector.close()
    }

    @Test
    fun reopenedCollectorContinuesLogicalIdsFromPersistedMaxId() {
        val first = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val firstId = first.onRequestSent(transaction())
        first.close()

        val second = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val secondId = second.onRequestSent(transaction())
        second.close()

        assertEquals(firstId + 1L, secondId)
    }

    @Test
    fun partialRecordRemainsRequestedAfterReopen() {
        val first = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val id = first.onRequestSent(transaction())
        // "Process death": the collector is closed without a response event.
        first.close()

        val second = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val row = peek(id)
        assertNotNull(row)
        // A partial record left by a crash reads as Requested, never completed (F031).
        assertEquals(Status.Requested, row!!.status)
        assertNull(row.responseCode)
        assertNull(row.error)
        second.close()
    }

    @Test
    fun transactionListenerFiresOnMainThreadAfterCommit() {
        val latch = CountDownLatch(1)
        val mainThreadSeen = CountDownLatch(1)
        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        collector.addTransactionListener(object : TransactionListener {
            override fun onTransactionsChanged() {
                if (android.os.Looper.getMainLooper().isCurrentThread) {
                    mainThreadSeen.countDown()
                }
                latch.countDown()
            }
        })
        val id = collector.onRequestSent(transaction())
        collector.onResponseReceived(transaction(id = id, responseCode = 200))
        assertTrue(collector.dispatcher.awaitIdle())
        collector.close()

        assertTrue("listener callback must be delivered", latch.await(10, TimeUnit.SECONDS))
        assertTrue("listener must be delivered on the main Looper", mainThreadSeen.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun firstCaptureWithNoPersistedCleanupStateNeverDeletesOldRows() {
        // Seed an old row older than any retention period.
        val oldDate = System.currentTimeMillis() - 2L * 365L * 24L * 3_600_000L
        val store = TransactionStore(app)
        try {
            store.insert(transaction(requestDate = oldDate, path = "/old", responseCode = 200))
        } finally {
            store.close()
        }
        // Fresh process: no persisted last-cleanup timestamp.
        assertTrue(retentionPrefs.edit().clear().commit())

        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_HOUR)
        val id = collector.onRequestSent(transaction())
        collector.onResponseReceived(transaction(id = id, responseCode = 200))
        assertTrue(collector.dispatcher.awaitIdle())
        collector.close()

        // The first capture after a restart never deletes (F030 upstream parity).
        assertNotNull(peek(1L))
    }

    @Test
    fun staleCleanupStateTriggersDeletionOnNextCapture() {
        val now = System.currentTimeMillis()
        val oldDate = now - 2L * 365L * 24L * 3_600_000L
        val recentDate = now - 24L * 3_600_000L
        val store = TransactionStore(app)
        try {
            store.insert(transaction(requestDate = oldDate, path = "/old", responseCode = 200))
            store.insert(transaction(requestDate = recentDate, path = "/recent", responseCode = 200))
        } finally {
            store.close()
        }
        // Last cleanup was 3 h ago: beyond the 2 h throttle for ONE_WEEK.
        retentionPrefs.edit().putLong("last_cleanup", now - 3L * 3_600_000L).commit()

        val collector = ChuckestCollector(app, false, RetentionManager.Period.ONE_WEEK)
        val id = collector.onRequestSent(transaction())
        collector.onResponseReceived(transaction(id = id, responseCode = 200))
        assertTrue(collector.dispatcher.awaitIdle())
        collector.close()

        val rows = TransactionStore(app).let { s ->
            try {
                s.getAll().map { it.path }.toSet()
            } finally {
                s.close()
            }
        }
        assertTrue("old row must be deleted", !rows.contains("/old"))
        assertTrue("recent row must survive", rows.contains("/recent"))
    }

    @Test
    fun foreverPeriodNeverDeletesEvenWhenThrottleExpired() {
        val now = System.currentTimeMillis()
        val oldDate = now - 2L * 365L * 24L * 3_600_000L
        val store = TransactionStore(app)
        try {
            store.insert(transaction(requestDate = oldDate, path = "/old", responseCode = 200))
        } finally {
            store.close()
        }
        retentionPrefs.edit().putLong("last_cleanup", now - 3L * 3_600_000L).commit()

        val collector = ChuckestCollector(app, false, RetentionManager.Period.FOREVER)
        val id = collector.onRequestSent(transaction())
        collector.onResponseReceived(transaction(id = id, responseCode = 200))
        assertTrue(collector.dispatcher.awaitIdle())
        collector.close()

        assertNotNull("FOREVER must not perform age-based deletion", peek(1L))
    }
}
