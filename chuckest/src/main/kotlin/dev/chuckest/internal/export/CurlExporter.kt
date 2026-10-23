package dev.chuckest.internal.export

import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.support.FormattedUrl

/** Generates a POSIX-shell command; every data argument is quoted independently. */
internal object CurlExporter {
    fun toCurl(transaction: Transaction): String = buildString {
        append("curl --request ").append(quote(transaction.method.orEmpty()))
        transaction.requestHeaders.orEmpty().forEach { (name, value) ->
            append(" --header ").append(quote("$name: $value"))
        }
        transaction.requestBody?.takeIf { it.isNotEmpty() }?.let {
            append(" --data-binary ").append(quote(it))
        }
        if (transaction.requestHeaders.orEmpty().any { (name, value) ->
                name.equals("Accept-Encoding", true) && value.split(',').any {
                    it.trim().substringBefore(';').equals("gzip", true) ||
                        it.trim().substringBefore(';').equals("br", true)
                }
            }) append(" --compressed")
        append(" -- ").append(quote(FormattedUrl.from(transaction.url, encoded = true)?.url ?: transaction.url.orEmpty()))
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
