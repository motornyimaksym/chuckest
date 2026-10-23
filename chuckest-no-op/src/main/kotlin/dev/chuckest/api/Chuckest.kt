package dev.chuckest.api

import android.content.Context
import android.content.Intent

/**
 * No-op facade for release builds.
 *
 * [isOp] is false. [getLaunchIntent] returns an empty intent that does not
 * launch any inspector screen. [dismissNotifications] has no effect. The
 * signatures are identical to the full [dev.chuckest.api.Chuckest] (F062).
 */
public object Chuckest {
    public val isOp: Boolean = false

    @JvmStatic
    public fun getLaunchIntent(context: Context): Intent = Intent()

    @JvmStatic
    public fun dismissNotifications(context: Context) {
        // No-op for the release artifact.
    }
}
