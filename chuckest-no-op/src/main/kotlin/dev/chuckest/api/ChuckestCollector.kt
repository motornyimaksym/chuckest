package dev.chuckest.api

import android.content.Context
import android.net.Uri

/**
 * No-op collector for release builds.
 *
 * No capture, storage, retention or notification side effects. [writeTransactions]
 * always returns the documented no-result value `null`. The public surface is
 * identical to the full [dev.chuckest.api.ChuckestCollector] (F062).
 *
 * @param context application context
 * @param showNotification accepted and stored; no notification is ever shown
 * @param retentionPeriod accepted and stored; no cleanup is ever performed
 */
public class ChuckestCollector
    @JvmOverloads
    constructor(
        context: Context,
        public var showNotification: Boolean = true,
        retentionPeriod: RetentionManager.Period = RetentionManager.Period.ONE_WEEK,
    ) {
        internal val retentionPeriod: RetentionManager.Period = retentionPeriod

        /**
         * Exports captured transactions to a file on disk.
         *
         * No-op: there are no captured transactions, so this always returns
         * `null` (documented no-result), never blocks on disk I/O and never
         * throws.
         */
        public fun writeTransactions(
            context: Context,
            startTimestamp: Long?,
            exportFormat: ExportFormat = ExportFormat.LOG,
        ): Uri? = null

        /**
         * Releases capture resources.
         *
         * No-op: the release collector holds no threads, storage or
         * listeners, so this never blocks and never throws.
         */
        public fun close(): Unit = Unit
    }
