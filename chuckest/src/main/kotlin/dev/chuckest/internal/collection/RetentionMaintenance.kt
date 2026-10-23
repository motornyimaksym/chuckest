package dev.chuckest.internal.collection

import android.content.Context
import dev.chuckest.api.RetentionManager

/**
 * Opportunistic, throttled retention (F027, F030).
 *
 * Parity with the pinned upstream `RetentionManager` semantics:
 * - `ONE_HOUR` triggers cleanup at most every 30 minutes; every other finite
 * period at most every 2 hours;
 * - cleanup is due only when `now - lastCleanup > frequency` (strict `>`);
 * - when no last-cleanup timestamp is persisted, the first call after a
 * process start treats "now" as the last cleanup (the initial baseline is persisted immediately; the first capture never
 * deletes); the persisted timestamp survives restarts;
 * - `FOREVER` performs no age-based deletion at all.
 *
 * There is no scheduler, service or alarm: maintenance runs as a side effect
 * of a capture event on the storage-writer thread. The clock and the
 * last-cleanup persistence are injected so the boundaries are testable
 * deterministically (T-F027, T-F030).
 */
internal class RetentionMaintenance(
    period: RetentionManager.Period,
    private val now: () -> Long,
    private val lastCleanup: LastCleanupState,
    private val deleteBefore: (Long) -> Int,
) {
    private val periodMillis: Long = period.toMillis()
    private val cleanupFrequencyMillis: Long =
        if (period == RetentionManager.Period.ONE_HOUR) CLEANUP_ONE_HOUR else CLEANUP_OTHER
    private val lock = Any()
    private var lastCleanupMillis: Long = 0L
    private var initialized = false

    /** Checks the throttle and runs one cleanup pass; safe from any thread. */
    fun doMaintenance() {
        if (periodMillis <= 0L) return
        synchronized(lock) {
            val nowMs = now()
            if (!initialized) {
                initialized = true
                lastCleanupMillis = lastCleanup.load(Long.MIN_VALUE)
                if (lastCleanupMillis == Long.MIN_VALUE || lastCleanupMillis > nowMs) {
                    lastCleanupMillis = nowMs
                    lastCleanup.save(nowMs)
                }
            }
            if (nowMs - lastCleanupMillis <= cleanupFrequencyMillis) return
            deleteBefore(nowMs - periodMillis)
            lastCleanupMillis = nowMs
            lastCleanup.save(nowMs)
        }
    }

    private fun RetentionManager.Period.toMillis(): Long = when (this) {
        RetentionManager.Period.ONE_HOUR -> 60L * 60_000L
        RetentionManager.Period.ONE_DAY -> 24L * 60L * 60_000L
        RetentionManager.Period.ONE_WEEK -> 7L * 24L * 60L * 60_000L
        RetentionManager.Period.FOREVER -> 0L
    }

    private companion object {
        const val CLEANUP_ONE_HOUR: Long = 30L * 60_000L
        const val CLEANUP_OTHER: Long = 2L * 60L * 60_000L
    }
}

/**
 * Last-cleanup timestamp persistence. Production uses `SharedPreferences`
 * (`commit` so the value is durable for the next process start, F030
 * "last cleanup survives restart"); tests use an in-memory fake.
 */
internal interface LastCleanupState {
    /** Returns the persisted timestamp, or [fallback] when nothing is stored. */
    fun load(fallback: Long): Long

    fun save(timeMillis: Long)
}

internal class PrefsLastCleanupState(context: Context) : LastCleanupState {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(fallback: Long): Long = prefs.getLong(KEY_LAST_CLEANUP, fallback)

    override fun save(timeMillis: Long) {
        prefs.edit().putLong(KEY_LAST_CLEANUP, timeMillis).commit()
    }

    private companion object {
        const val PREFS_NAME = "chuckest_retention"
        const val KEY_LAST_CLEANUP = "last_cleanup"
    }
}
