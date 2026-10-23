package dev.chuckest.internal.support

import okhttp3.Headers

/**
 * Fixed header redaction contract (F017).
 *
 * - names match case-insensitively;
 * - every stored occurrence of a redacted name becomes [REDACTED_VALUE];
 * - header order and duplicate values are preserved;
 * - a new [Headers] instance is produced; the network headers are never
 * mutated.
 */
internal object HeaderRedaction {
    internal const val REDACTED_VALUE = "**"

    internal fun redact(headers: Headers, names: Set<String>): Headers {
        if (names.isEmpty()) return headers
        val builder = Headers.Builder()
        headers.forEach { (name, value) ->
            val redacted = names.any { name.equals(it, ignoreCase = true) }
            builder.add(name, if (redacted) REDACTED_VALUE else value)
        }
        return builder.build()
    }
}
