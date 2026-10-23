package dev.chuckest.api

import android.content.Context

/**
 * Retention policy for captured transactions.
 *
 * No-op declaration: identical public contract to the full implementation,
 * no storage or side effects (F062). The period value is stored only.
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
