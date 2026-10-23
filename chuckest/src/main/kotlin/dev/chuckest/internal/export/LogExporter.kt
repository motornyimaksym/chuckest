package dev.chuckest.internal.export

import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.support.FormattedUrl
import dev.chuckest.internal.support.formatBytes

/**
 * Plain-text log export (F050/F051).
 *
 * Mirrors the pinned `TransactionDetailsSharable` / `TransactionListDetailsSharable`
 * structure (sections, headers, formatted body, sizes) using stable English
 * labels; header/body redaction is already baked into the stored
 * [Transaction] fields, so exported text never contains secrets.
 *
 * Pure Kotlin (no Android types) so content is unit-tested on the JVM.
 */
internal object LogExporter {

    const val EXPORT_PREFIX = "----- HTTP transactions -----"
    const val EXPORT_SEPARATOR = "==================================="
    const val EXPORT_POSTFIX = "----- End of HTTP transactions -----"

    fun formatSingle(transaction: Transaction, encodeUrls: Boolean = false): String {
        val sb = StringBuilder()
        val url = FormattedUrl.from(transaction.url, encodeUrls)?.url ?: transaction.url.orEmpty()
        sb.append("URL: ").append(url).append('\n')
        if (!transaction.hostIp.isNullOrEmpty()) {
            sb.append("Host IP: ").append(transaction.hostIp).append('\n')
        }
        sb.append("Method: ").append(transaction.method ?: "").append('\n')
        sb.append("Protocol: ").append(transaction.protocol ?: "").append('\n')
        sb.append("Status: ").append(statusText(transaction)).append('\n')
        sb.append("SSL: ").append(if (transaction.isSsl) "Yes" else "No").append('\n')
        sb.append('\n')
        transaction.requestDate?.let { sb.append("Request time: ").append(timestamp(it)).append('\n') }
        transaction.responseDate?.let { sb.append("Response time: ").append(timestamp(it)).append('\n') }
        transaction.tookMs?.let { sb.append("Duration: ").append(it).append(" ms").append('\n') }
        sb.append('\n')
        sb.append("Request size: ").append(formatBytes(transaction.requestPayloadSize ?: 0L)).append('\n')
        sb.append("Response size: ").append(formatBytes(transaction.responsePayloadSize ?: 0L)).append('\n')
        val total = (transaction.requestPayloadSize ?: 0L) + (transaction.responsePayloadSize ?: 0L)
        sb.append("Total size: ").append(formatBytes(total)).append('\n')
        sb.append('\n')

        sb.append("---------- Request ----------").append("\n\n")
        appendHeaders(sb, transaction.requestHeaders)
        appendBody(sb, transaction.requestBody, transaction.isRequestBodyEncoded)
        sb.append("\n\n")

        sb.append("---------- Response ----------").append("\n\n")
        appendHeaders(sb, transaction.responseHeaders)
        appendBody(sb, transaction.responseBody, transaction.isResponseBodyEncoded)
        return sb.toString()
    }

    fun formatList(transactions: List<Transaction>, encodeUrls: Boolean = false): String =
        buildString {
            append(EXPORT_PREFIX).append('\n')
            transactions.forEachIndexed { index, txn ->
                if (index > 0) {
                    append('\n').append(EXPORT_SEPARATOR).append('\n')
                }
                append(formatSingle(txn, encodeUrls))
            }
            append('\n').append(EXPORT_POSTFIX).append('\n')
        }

    private fun statusText(transaction: Transaction): String = when {
        transaction.error != null -> "Failed: ${transaction.error}"
        transaction.responseCode == null -> "Pending"
        else -> "${transaction.responseCode} ${transaction.responseMessage.orEmpty()}".trim()
    }

    private fun timestamp(millis: Long): String =
        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(millis))

    private fun appendHeaders(sb: StringBuilder, headers: List<Pair<String, String>>?) {
        headers.orEmpty().forEach { (name, value) ->
            sb.append(name).append(": ").append(value).append('\n')
        }
        if (!headers.isNullOrEmpty()) sb.append('\n')
    }

    private fun appendBody(sb: StringBuilder, body: String?, encoded: Boolean) {
        if (body.isNullOrEmpty()) {
            sb.append(if (encoded) "Body omitted (binary/encoded)" else "Body is empty")
        } else {
            sb.append(body)
        }
    }
}
