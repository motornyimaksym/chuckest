package dev.chuckest.internal.support

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * draws the inspector content inside the system bars (edge-to-edge on
 * modern targets) and pads the content root by the insets so nothing overlaps
 * the status/navigation bars. Platform-only (WindowInsets), no AndroidX.
 */
internal object EdgeToEdge {

    fun apply(activity: Activity, contentRoot: View) {
        activity.window.decorView.setOnApplyWindowInsetsListener { view, insets ->
            val top: Int
            val bottom: Int
            val left: Int
            val right: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                left = bars.left
                top = bars.top
                right = bars.right
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                right = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            contentRoot.setPadding(left, top, right, bottom)
            view.onApplyWindowInsets(insets)
        }
    }
}
