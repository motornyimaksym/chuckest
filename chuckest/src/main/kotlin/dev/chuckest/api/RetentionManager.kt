package dev.chuckest.api

import android.content.Context

/**
 * Retention policy for captured transactions.
 *
 * The period is a value contract shared by the collector and the retention
 * maintenance pipeline. One-hour retention triggers opportunistic
 * cleanup at most every 30 minutes; all other periods at most every 2 hours.
 * Cleanup is opportunistic and throttled, not a persistent scheduler
 * (F027, F030). Construction must stay side-effect free; [FOREVER] disables
 * age-based deletion.
 */
public class RetentionManager
    @JvmOverloads
    constructor(
        context: Context,
        public val period: Period = Period.ONE_WEEK,
    ) {
        public enum class Period {
            ONE_HOUR,
            ONE_DAY,
            ONE_WEEK,
            FOREVER,
        }
    }
