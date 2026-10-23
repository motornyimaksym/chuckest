package dev.chuckest

import dev.chuckest.api.RetentionManager
import dev.chuckest.internal.collection.LastCleanupState
import dev.chuckest.internal.collection.RetentionMaintenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * deterministic retention tests (T-F027, T-F030): fake clock, fake
 * last-cleanup persistence and a recording deleter. Covers cutoff
 * boundaries, FOREVER, throttling (30 min for ONE_HOUR, 2 h otherwise),
 * strict `>` due check, process-restart persistence and concurrent calls.
 */
class RetentionPolicyTest {

    private class MemLastCleanup : LastCleanupState {
        var persisted: Long = 0L
        var saves = 0
        override fun load(fallback: Long): Long {
            saveLoadCount++
            return if (persisted == 0L) fallback else persisted
        }

        override fun save(timeMillis: Long) {
            persisted = timeMillis
            saves++
        }

        var saveLoadCount = 0
    }

    private class RecordingDeleter {
        val thresholds = mutableListOf<Long>()
        val deleted = mutableListOf<Long>()
        val counter = AtomicInteger(0)
        fun invoke(rows: Map<Long, Long>) = rows
            .filterValues { it <= thresholds.last() }
            .keys
            .also {
                deleted += it
                counter.incrementAndGet()
            }
            .size
    }

    private class FixedClock(var value: Long)

    private fun maintenance(
        period: RetentionManager.Period,
        clock: FixedClock,
        state: MemLastCleanup,
        rows: MutableMap<Long, Long>,
    ): Pair<RetentionMaintenance, RecordingDeleter> {
        val deleter = RecordingDeleter()
        val m = RetentionMaintenance(
            period = period,
            now = { clock.value },
            lastCleanup = state,
            deleteBefore = { threshold ->
                deleter.thresholds += threshold
                val doomed = rows.entries.filter { it.value <= threshold }.map { it.key }
                doomed.forEach { rows.remove(it) }
                deleter.deleted += doomed
                deleter.counter.incrementAndGet()
                doomed.size
            },
        )
        return m to deleter
    }

    private fun rows(vararg dates: Long): MutableMap<Long, Long> =
        dates.associateTo(mutableMapOf()) { it to it }

    @Test
    fun oneHourCutoffDeletesInclusiveAtCutoff() {
        val clock = FixedClock(10_000_000L)
        val state = MemLastCleanup().also { it.persisted = clock.value - 31 * 60_000L }
        val rows = rows(6_399_999L, 6_400_000L, 6_400_001L)
        val (m, deleter) = maintenance(RetentionManager.Period.ONE_HOUR, clock, state, rows)
        m.doMaintenance()
        // Threshold is exactly now - 1h; rows <= threshold are removed (F027).
        assertEquals(listOf(6_400_000L), deleter.thresholds)
        assertEquals(setOf(6_399_999L, 6_400_000L), deleter.deleted.toSet())
        assertTrue(rows.containsKey(6_400_001L))
        assertEquals(clock.value, state.persisted)
    }

    @Test
    fun oneDayAndOneWeekCutoffsUseDocumentedPeriods() {
        val clock = FixedClock(100_000_000L)
        for (period in listOf(
            RetentionManager.Period.ONE_DAY to 86_400_000L,
            RetentionManager.Period.ONE_WEEK to 604_800_000L,
        )) {
            val (p, expectedPeriod) = period
            val state = MemLastCleanup().also { it.persisted = clock.value - 3L * 60L * 60_000L }
            val (m, deleter) = maintenance(p, clock, state, rows())
            m.doMaintenance()
            assertEquals(listOf(clock.value - expectedPeriod), deleter.thresholds)
        }
    }

    @Test
    fun foreverNeverDeletesAndNeverSaves() {
        val clock = FixedClock(5L)
        val state = MemLastCleanup().also { it.persisted = 1L }
        val (m, deleter) = maintenance(
            RetentionManager.Period.FOREVER, clock, state, rows(1L, 2L, 3L)
        )
        m.doMaintenance()
        m.doMaintenance()
        assertTrue(deleter.thresholds.isEmpty())
        assertTrue(deleter.deleted.isEmpty())
        assertEquals(1L, state.persisted)
        assertEquals(0, state.saves)
    }

    @Test
    fun firstCallAfterProcessStartNeverDeletes() {
        val clock = FixedClock(1_000L)
        val state = MemLastCleanup() // nothing persisted: fresh process
        val (m, deleter) = maintenance(
            RetentionManager.Period.ONE_HOUR, clock, state, rows(1L)
        )
        m.doMaintenance()
        // No persisted timestamp: "now" is treated as the last cleanup, so the
        // first capture after a restart never deletes (upstream parity).
        assertTrue(deleter.thresholds.isEmpty())
        assertEquals(0, state.saves)
        // Crossing the 30-minute frequency makes the next call due.
        clock.value += 30 * 60_000L + 1L
        m.doMaintenance()
        assertEquals(1, deleter.thresholds.size)
        assertEquals(1, state.saves)
    }

    @Test
    fun oneHourFrequencyIs30MinutesAndOthersUse2Hours() {
        for ((period, frequency) in listOf(
            RetentionManager.Period.ONE_HOUR to 30L * 60_000L,
            RetentionManager.Period.ONE_DAY to 2L * 60L * 60_000L,
            RetentionManager.Period.ONE_WEEK to 2L * 60L * 60_000L,
        )) {
            val clock = FixedClock(1_000_000L)
            // Exactly at the frequency boundary: strict '>' means not due.
            val state = MemLastCleanup().also { it.persisted = clock.value - frequency }
            val (m, deleter) = maintenance(period, clock, state, rows(1L))
            m.doMaintenance()
            assertTrue("not due at exactly $frequency ms", deleter.thresholds.isEmpty())
            // One millisecond past the boundary: due.
            clock.value += 1L
            m.doMaintenance()
            assertEquals(1, deleter.thresholds.size)
        }
    }

    @Test
    fun lastCleanupSurvivesNewInstance() {
        val clock = FixedClock(1_000L)
        val state = MemLastCleanup()
        val (m1, d1) = maintenance(RetentionManager.Period.ONE_DAY, clock, state, rows(1L))
        // Seed the persisted state as if a previous process cleaned at t-10d.
        state.persisted = clock.value - 10L * 24L * 60L * 60_000L
        m1.doMaintenance()
        assertEquals(1, d1.thresholds.size)
        val (m2, d2) = maintenance(RetentionManager.Period.ONE_DAY, clock, state, rows(1L))
        m2.doMaintenance()
        assertTrue("throttled within the 2 h frequency", d2.thresholds.isEmpty())
        clock.value += 2L * 60L * 60_000L + 1L
        m2.doMaintenance()
        assertEquals(1, d2.thresholds.size)
    }

    @Test
    fun concurrentMaintenanceRunsAtMostOneCleanup() {
        val clock = FixedClock(1_000L)
        val state = MemLastCleanup().also { it.persisted = clock.value - 3L * 60L * 60_000L }
        val rows = rows(1L)
        val (m, deleter) = maintenance(
            RetentionManager.Period.ONE_DAY, clock, state, rows
        )
        val threads = 16
        val start = CountDownLatch(threads)
        val done = CountDownLatch(threads)
        repeat(threads) {
            Thread {
                start.countDown()
                start.await()
                m.doMaintenance()
                done.countDown()
            }.start()
        }
        val finished = done.await(30, TimeUnit.SECONDS)
        assertTrue("all maintenance threads must finish", finished)
        assertEquals("exactly one cleanup under concurrency", 1, deleter.counter.get())
    }

    @Test
    fun repeatedCallsWithinFrequencyCleanOnce() {
        val clock = FixedClock(1_000L)
        val state = MemLastCleanup().also { it.persisted = clock.value - 3L * 60L * 60_000L }
        val (m, deleter) = maintenance(RetentionManager.Period.ONE_WEEK, clock, state, rows(1L))
        repeat(5) { m.doMaintenance() }
        assertEquals(1, deleter.thresholds.size)
        assertEquals(1, state.saves)
        assertFalse(deleter.thresholds.first() >= clock.value)
    }
}
