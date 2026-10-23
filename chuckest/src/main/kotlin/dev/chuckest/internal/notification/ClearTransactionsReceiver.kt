package dev.chuckest.internal.notification

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.chuckest.internal.storage.TransactionStore

/**
 * Non-exported broadcast receiver for the notification "Clear" action
 * (F058/F059). Runs the deletion on a short async fragment
 * (`goAsync`) so the receiver never blocks the main thread; the store write
 * is serialized by SQLite so a racing capture either commits before or after
 * the clear, never partially.
 */
internal class ClearTransactionsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        val worker = Thread {
            try {
                val store = TransactionStore(context.applicationContext)
                try {
                    store.deleteAll()
                } finally {
                    store.close()
                }
                NotificationController.cancelAllLive()
            } catch (_: Exception) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(context, dev.chuckest.R.string.chuckest_list_error, android.widget.Toast.LENGTH_SHORT).show()
                }
            } finally {
                pendingResult.finish()
            }
        }
        worker.start()
    }

    private companion object {
        const val TRANSACTION_NOTIFICATION_ID = 1138
    }
}
