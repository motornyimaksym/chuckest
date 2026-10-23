package dev.chuckest.internal.notification

import android.content.Context
import android.os.Build
import dev.chuckest.api.Chuckest

/**
 * Dynamic shortcut for the inspector (F060).
 *
 * Registered once per process on API 25+ when the interceptor is built with
 * `createShortcut` enabled (default). Unsupported API and system failures
 * (unavailable ShortcutManager etc.) are contained — a shortcut failure never
 * stops HTTP capture.
 */
internal object ShortcutController {

    private const val SHORTCUT_ID = "chuckest_inspector"

    @Volatile
    private var initialized = false

    /** Idempotent per-process registration. */
    fun ensureRegistered(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    val manager = context.getSystemService(Context.SHORTCUT_SERVICE)
                            as android.content.pm.ShortcutManager
                    if (manager.dynamicShortcuts.none { it.id == SHORTCUT_ID }) {
                        manager.addDynamicShortcuts(
                            listOf(
                                android.content.pm.ShortcutInfo.Builder(context, SHORTCUT_ID)
                                    .setShortLabel(context.getString(dev.chuckest.R.string.chuckest_shortcut_label))
                                    .setIntent(Chuckest.getLaunchIntent(context))
                                    .build(),
                            ),
                        )
                    }
                }
            }
        }
    }
}
