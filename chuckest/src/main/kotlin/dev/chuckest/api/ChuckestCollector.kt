package dev.chuckest.api

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import dev.chuckest.internal.collection.CollectorDispatcher
import dev.chuckest.internal.collection.PrefsLastCleanupState
import dev.chuckest.internal.collection.RetentionMaintenance
import dev.chuckest.internal.collection.TransactionListener
import dev.chuckest.internal.collection.TransactionWriter
import dev.chuckest.internal.export.ExportFiles
import dev.chuckest.internal.export.ExportShare
import dev.chuckest.internal.export.EXPORT_CREATOR_VERSION
import dev.chuckest.internal.export.HarExporter
import dev.chuckest.internal.export.LogExporter
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.storage.TransactionStore
import dev.chuckest.internal.support.ChuckestRuntime

/**
 * Collector for captured HTTP transactions.
 *
 * Owns the retention policy, notification visibility switch and the public
 * programmatic export entry point. Capture events arrive through
 * [onRequestSent]/[onResponseReceived] from the interceptor and are written
 * by a bounded serialized queue; UI invalidation is delivered on the main
 * Looper via [TransactionListener] callbacks.
 *
 * @param context application context
 * @param showNotification whether to show the HTTP activity notification
 * @param retentionPeriod retention period for captured transactions
 */
public class ChuckestCollector
    @JvmOverloads
    constructor(
        context: Context,
        public var showNotification: Boolean = true,
        retentionPeriod: RetentionManager.Period = RetentionManager.Period.ONE_WEEK,
    ) {
        private val appContext: Context = context.applicationContext ?: context
        internal val retentionPeriod: RetentionManager.Period = retentionPeriod

        /** Export reads share one lazily-created store connection. */
        private var exportStore: TransactionStore? = null

        /** notification controller (buffer, channel, clear action). */
        private val notificationController: dev.chuckest.internal.notification.NotificationController by lazy {
            dev.chuckest.internal.notification.NotificationController(appContext)
        }

        // identity registration so the in-library inspector screens
        // observe this collector's invalidations. No capture side effect:
        // no threads, storage or network work happens here .
        init {
            ChuckestRuntime.register(this)
        }

        /**
         * Serialized capture writer; created lazily on the first capture
         * event so construction has no capture side effects .
         */
        internal val dispatcher: CollectorDispatcher by lazy {
            val store: TransactionWriter = TransactionStore(appContext)
            CollectorDispatcher(
                writer = store,
                retention = RetentionMaintenance(
                    period = retentionPeriod,
                    now = { System.currentTimeMillis() },
                    lastCleanup = PrefsLastCleanupState(appContext),
                    deleteBefore = { threshold -> store.deleteBefore(threshold) },
                ),
                postOnMain = { runnable -> Handler(Looper.getMainLooper()).post(runnable) },
                executor = CollectorDispatcher.boundedSingleThreadExecutor(
                    CollectorDispatcher.DEFAULT_QUEUE_CAPACITY,
                ),
            )
        }

        /**
         * Request-phase capture event (F026). Cheap and non-blocking: assigns
         * the logical transaction id and queues the request insert. Must be
         * called before [onResponseReceived] for the same transaction.
         */
        internal fun onRequestSent(transaction: Transaction): Long {
            val id = dispatcher.onRequestSent(transaction)
            if (showNotification && id != 0L) {
                runCatching { notificationController.show(transaction.copy(id = id)) }
            }
            return id
        }

        /**
         * Request-body capture event (F007): persists the bounded raw
         * capture and the decoded display text for an already-assigned logical
         * id. Must be queued between [onRequestSent] and
         * [onResponseReceived] so the request-side columns are committed
         * before the terminal response transition.
         */
        internal fun onRequestBodyCaptured(
            id: Long,
            bodyText: String?,
            isEncoded: Boolean,
            rawBytes: ByteArray?,
        ) {
            dispatcher.onRequestBodyCaptured(id, bodyText, isEncoded, rawBytes)
        }

        /**
         * Terminal capture event: response or error (F026). Queues the
         * terminal update; a late event cannot overwrite a row that already
         * reached a terminal state.
         *
         * [rawBytes] is the bounded raw capture of the response body;
         * persisted as the response payload asset alongside the terminal row.
         */
        internal fun onResponseReceived(transaction: Transaction, rawBytes: ByteArray? = null) {
            dispatcher.onResponseReceived(transaction, rawBytes)
            // F058/F059: refresh the notification after a terminal event; a
            // notification failure must never affect the capture path.
            if (showNotification) {
                runCatching { notificationController.show(transaction) }
            }
        }

        internal fun addTransactionListener(listener: TransactionListener) =
            dispatcher.addTransactionListener(listener)

        internal fun removeTransactionListener(listener: TransactionListener) =
            dispatcher.removeTransactionListener(listener)

        /**
         * Releases the capture writer thread and storage.
         *
         * Blocks until queued capture work drains. The collector is one-shot:
         * it cannot be reused after [close] returns.
         */
        public fun close(): Unit {
            dispatcher.close()
            exportStore?.close()
            exportStore = null
        }

        /**
         * Exports captured transactions to a file on disk.
         *
         * This function is blocking and performs disk I/O; call it from a
         * background thread, not the main thread.
         *
         * @param context application context
         * @param startTimestamp inclusive lower bound on transaction request
         * date; `null` means no lower bound (all transactions)
         * @return content URI of the exported file, or `null` when no matching
         * transactions exist or the export failed
         */
        public fun writeTransactions(
            context: Context,
            startTimestamp: Long?,
            exportFormat: ExportFormat = ExportFormat.LOG,
        ): Uri? {
            val appContext = context.applicationContext
            val store = exportStore ?: TransactionStore(appContext).also { exportStore = it }
            val transactions =
                if (startTimestamp == null) {
                    store.getAll()
                } else {
                    store.getAfterTimestamp(startTimestamp)
                }
            if (transactions.isEmpty()) return null

            val har = exportFormat == ExportFormat.HAR
            val content =
                if (har) {
                    HarExporter.harJson(transactions, "Chuckest", EXPORT_CREATOR_VERSION)
                } else {
                    LogExporter.formatList(transactions)
                }
            val file = ExportFiles.writeExport(
                appContext,
                content,
                "api_transactions",
                extension = if (har) "har" else "log",
            ) ?: return null
            val uri = ExportShare.uriFor(appContext, file)
            if (uri == null) file.delete()
            return uri
        }
    }
