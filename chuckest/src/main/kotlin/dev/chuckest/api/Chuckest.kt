package dev.chuckest.api

import android.content.Context
import android.content.Intent

/**
 * Public facade for launch and general API.
 *
 * [isOp] is true in the full implementation; the no-op artifact reports false.
 * [getLaunchIntent] opens the inspector activity.
 * [dismissNotifications] dismisses live HTTP activity notifications.
 *
 * @see ChuckestInterceptor
 * @see ChuckestCollector
 */
public object Chuckest {
    public val isOp: Boolean = true

    @JvmStatic
    public fun getLaunchIntent(context: Context): Intent =
        Intent(Intent.ACTION_VIEW)
            .setClassName(context.packageName, "dev.chuckest.internal.ui.MainActivity")

    @JvmStatic
    public fun dismissNotifications(context: Context) {
        // cancels the live HTTP-activity notifications (buffer stays for
        // the next refresh; upstream parity).
        runCatching { dev.chuckest.internal.notification.NotificationController.cancelAllLive() }
    }
}
