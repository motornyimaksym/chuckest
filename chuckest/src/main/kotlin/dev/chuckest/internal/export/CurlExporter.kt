package dev.chuckest.internal.export

import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.support.FormattedUrl

/**
 * Single-transaction cURL command generator (F052).
 *
 * Mirrors the pinned `TransactionCurlCommandSharable` shell dialect:
 * - headers are emitted inside double quotes with `\`, `"`, `$` and `` ` ``
 * escaped;
 * - the body uses `$'...'` quoting with `\`, `'` and newline escaped;
 * - `--compressed` is added when Accept-Encoding advertises gzip or br;
 * - the URL is emitted in encoded form.
 *
 * Pure Kotlin (no Android types) so escaping is unit-tested on the JVM.
 */
internal object CurlExporter {

    fun toCurl(transaction: Transaction): String {
        val sb = StringBuilder()
        sb.append("curl -X ").append(transaction.method ?: "")

        var compressed = false
        transaction.requestHeaders.orEmpty().forEach { (name, value) ->
            if (isCompressed(name, value)) compressed = true
            sb.append(" -H \"").append(name).append(": ").append(escapeHeaderValue(value)).append("\"")
        }

        val body = transaction.requestBody
        if (!body.isNullOrEmpty()) {
            sb.append(" --data $'").append(escapeRequestBody(body)).append("'")
        }

        sb.append(if (compressed) " --compressed " else " ")
        sb.append(FormattedUrl.from(transaction.url, encoded = true)?.url ?: transaction.url.orEmpty())
        return sb.toString()
    }

    private fun isCompressed(name: String, value: String): Boolean =
        "Accept-Encoding".equals(name, ignoreCase = true) &&
            ("gzip".contains(value, ignoreCase = true) || "br".contains(value, ignoreCase = true))

    /** Escape characters that keep their special meaning inside double quotes. */
    private fun escapeHeaderValue(value: String): String =
        value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("$", "\\$")
            .replace("`", "\\`")

    /** Escape characters with a special meaning inside `$'...'` quoting. */
    private fun escapeRequestBody(body: String): String =
        body
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
}
