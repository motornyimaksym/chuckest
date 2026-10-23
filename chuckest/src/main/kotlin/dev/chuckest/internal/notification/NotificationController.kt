package dev.chuckest.internal.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import dev.chuckest.R
import dev.chuckest.api.Chuckest
import dev.chuckest.internal.model.Transaction

/**
 * Low-noise HTTP activity notification (F058/F059).
 *
 * Mirrors the pinned `NotificationHelper`: one in-progress-style notification
 * (InboxStyle) with the latest up to 10 transactions for this controller, a
 * distinct-transaction count, tap → inspector launch, clear action, and no
 * notification while the inspector is foreground or when notifications are
 * disabled.
 *
 * Platform-only: Notification.Builder, no AndroidX NotificationCompat. Each
 * controller owns its buffer/notification id (a process can host several
 * collectors); the clear action cancels every live notification via the
 * registry.
 */
internal class NotificationController(private val context: Context) {

    companion object {
        const val CHANNEL_ID = "chuckest_transactions"
        const val TRANSACTION_NOTIFICATION_ID = 1138
        const val CLEAR_REQUEST_CODE = 11

        private val live = java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<NotificationController, Boolean>(),
        )
        private val idSeq = java.util.concurrent.atomic.AtomicInteger()

        /** Cancels every live notification (clear action, F058). */
        fun cancelAllLive() {
            for (controller in live) controller.dismiss()
        }
    }

    private val notificationManager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private val notificationId: Int =
        TRANSACTION_NOTIFICATION_ID + idSeq.getAndIncrement() * 1000

    private val buffer = Buffer()

    private val launchIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            context,
            notificationId,
            Chuckest.getLaunchIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag(),
        )
    }

    private val clearAction: Notification.Action by lazy {
        val clearIntent = PendingIntent.getBroadcast(
            context,
            CLEAR_REQUEST_CODE,
            android.content.Intent(context, ClearTransactionsReceiver::class.java),
            immutableFlag(),
        )
        Notification.Action(
            R.drawable.chuckest_ic_clear,
            context.getString(R.string.chuckest_clear),
            clearIntent,
        )
    }

    init {
        live.add(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.chuckest_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
            notificationManager.createNotificationChannel(channel)
        }
    }

    /** Records a transaction and refreshes the notification (unless suppressed). */
    fun show(transaction: Transaction) {
        buffer.add(transaction)
        if (InspectorForeground.isInForeground || !canShowNotifications()) return
        notificationManager.notify(notificationId, buildNotification())
    }

    /** Cancels this controller's notification (public dismiss contract, F059). */
    fun dismiss() {
        notificationManager.cancel(notificationId)
    }

    private fun buildNotification(): Notification {
        val buffered = buffer.entries()
        val count = buffer.uniqueCount()
        val builder = newBuilder()
            .setContentIntent(launchIntent)
            .setLocalOnly(true)
            .setSmallIcon(R.drawable.chuckest_ic_notification)
            .setContentTitle(context.getString(R.string.chuckest_http_notification_title))
            .setAutoCancel(true)
            .addAction(clearAction)

        val inbox = Notification.InboxStyle()
        // Newest first (upstream iterates the buffer in reverse).
        for (i in buffered.indices.reversed()) {
            val txn = buffered[i]
            if (i == buffered.lastIndex) builder.setContentText(txn.notificationText())
            inbox.addLine(txn.notificationText())
        }
        builder.setStyle(inbox)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setSubText(count.toString())
        } else {
            builder.setNumber(count)
        }
        return builder.build()
    }

    private fun newBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

    private fun canShowNotifications(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            notificationManager.areNotificationsEnabled()
        } else {
            true
        }

    private fun immutableFlag(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }

    /** Latest-transactions buffer for one controller (10 entries, distinct ids). */
    private class Buffer {
        private val entries = LinkedHashMap<Long, Transaction>()
        private val ids = HashSet<Long>()

        @Synchronized
        fun add(transaction: Transaction) {
            if (transaction.id == 0L) return
            entries.remove(transaction.id)
            entries[transaction.id] = transaction
            ids.add(transaction.id)
            while (entries.size > BUFFER_SIZE) {
                val oldest = entries.keys.first()
                entries.remove(oldest)
            }
        }

        @Synchronized
        fun entries(): List<Transaction> = entries.values.toList()

        @Synchronized
        fun uniqueCount(): Int = ids.size

        private companion object {
            const val BUFFER_SIZE = 10
        }
    }
}

/** App-wide foreground state maintained by the inspector activities (F059). */
internal object InspectorForeground {
    @Volatile
    var isInForeground: Boolean = false
        internal set
}

/** One notification line: "METHOD url (status)". */
internal fun Transaction.notificationText(): String =
    buildString {
        append(method ?: "")
        append(' ')
        append(url.orEmpty())
        responseCode?.let { append(" ($it)") }
    }
