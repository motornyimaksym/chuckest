package dev.chuckest.internal.support

import java.util.Locale

/**
 * Human-readable byte count for list rows and the detail overview.
 *
 * Pure function: no Android types, so it is unit-testable on the JVM.
 * Negative counts (unknown size recorded as -1 by upstream parity) render
 * as a dash.
 */
internal fun formatBytes(bytes: Long): String = when {
    bytes < 0 -> "—"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
