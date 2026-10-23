package dev.chuckest.internal.export

import dev.chuckest.internal.model.Transaction
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * HTTP Archive 1.2 export (F053/F054).
 *
 * Mirrors the pinned upstream `Har` model tree (`Log` → `Entry` → request/
 * response/...), serialized with [MinimalJsonWriter] instead of Gson:
 * - `null` fields are omitted (NON_NULL semantics), except the response
 * content EMPTY replacement and always-set defaults;
 * - empty cookies lists are emitted as `[]`;
 * - `startedDateTime` uses ISO-8601 UTC (`yyyy-MM-dd'T'HH:mm:ss.SSS'Z'`);
 * upstream used `SimpleDateFormat(..., Locale.US)` with the default time
 * zone — UTC is a deliberate, documented improvement for determinism;
 * - response body size treats 304 as 0 (upstream parity).
 *
 * Pure Kotlin (no Android types) so the schema and field mapping are
 * unit-tested on the JVM.
 */
/** Library version reported in the HAR creator field. */
internal const val EXPORT_CREATOR_VERSION = "0.1.0"

internal object HarExporter {

    fun harJson(transactions: List<Transaction>, creatorName: String, creatorVersion: String): String {
        val w = MinimalJsonWriter()
        w.beginObject()
        w.name("log")
        w.beginObject()
        w.name("version").value("1.2")
        w.name("creator")
        w.beginObject()
        w.name("name").value(creatorName)
        w.name("version").value(creatorVersion)
        w.endObject()
        w.name("entries")
        w.beginArray()
        transactions.forEach { txn -> writeEntry(w, txn) }
        w.endArray()
        w.endObject()
        w.endObject()
        return w.toString()
    }

    fun entryJson(transaction: Transaction): String {
        val writer = MinimalJsonWriter()
        writeEntry(writer, transaction)
        return writer.toString()
    }

    private fun writeEntry(w: MinimalJsonWriter, txn: Transaction) {
        w.beginObject()
        txn.requestDate?.let { w.name("startedDateTime").value(harTimestamp(it)) }
        w.name("time").value(timingsTotal(txn))
        w.name("request")
        writeRequest(w, txn)
        w.name("response")
        writeResponse(w, txn)
        w.name("cache")
        w.beginObject()
        w.endObject()
        w.name("timings")
        writeTimings(w, txn)
        txn.hostIp?.let { w.name("serverIPAddress").value(it) }
        w.endObject()
    }

    private fun writeRequest(w: MinimalJsonWriter, txn: Transaction) {
        w.beginObject()
        w.name("method").value(txn.method ?: "")
        w.name("url").value(txn.url ?: "")
        w.name("httpVersion").value(txn.protocol ?: "")
        w.name("cookies")
        w.beginArray()
        w.endArray()
        w.name("headers")
        w.beginArray()
        txn.requestHeaders.orEmpty().forEach { (name, value) ->
            w.beginObject()
            w.name("name").value(name)
            w.name("value").value(value)
            w.endObject()
        }
        w.endArray()
        w.name("queryString")
        w.beginArray()
        txn.url?.toHttpUrlOrNull()?.let { url ->
            for (i in 0 until url.querySize) {
                w.beginObject()
                w.name("name").value(url.queryParameterName(i))
                w.name("value").value(url.queryParameterValue(i).orEmpty())
                w.endObject()
            }
        }
        w.endArray()
        if (txn.requestPayloadSize != null) {
            w.name("postData")
            w.beginObject()
            w.name("mimeType").value(txn.requestContentType ?: "application/octet-stream")
            txn.requestBody?.let { w.name("text").value(it) }
            w.endObject()
        }
        w.name("headersSize").value(txn.requestHeadersSize ?: 0L)
        w.name("bodySize").value(txn.requestPayloadSize ?: 0L)
        val total = (txn.requestHeadersSize ?: 0L) + (txn.requestPayloadSize ?: 0L)
        w.name("totalSize").value(total)
        w.endObject()
    }

    private fun writeResponse(w: MinimalJsonWriter, txn: Transaction) {
        w.beginObject()
        w.name("status").value(txn.responseCode ?: 0)
        w.name("statusText").value(txn.responseMessage ?: "")
        w.name("httpVersion").value(txn.protocol ?: "")
        w.name("cookies")
        w.beginArray()
        w.endArray()
        w.name("headers")
        w.beginArray()
        txn.responseHeaders.orEmpty().forEach { (name, value) ->
            w.beginObject()
            w.name("name").value(name)
            w.name("value").value(value)
            w.endObject()
        }
        w.endArray()
        w.name("content")
        if (txn.responsePayloadSize != null) {
            w.beginObject()
            w.name("size").value(txn.responsePayloadSize)
            w.name("mimeType").value(txn.responseContentType ?: "application/octet-stream")
            txn.responseBody?.let { w.name("text").value(it) }
            w.endObject()
        } else {
            w.beginObject()
            w.name("size").value(0L)
            w.name("compression").value(0)
            w.name("mimeType").value("text/plain")
            w.name("text").value("")
            w.endObject()
        }
        w.name("redirectURL").value("")
        w.name("headersSize").value(txn.responseHeadersSize ?: 0L)
        val bodySize = if (txn.responseCode == 304) 0L else (txn.responsePayloadSize ?: 0L)
        w.name("bodySize").value(bodySize)
        w.name("totalSize").value((txn.responseHeadersSize ?: 0L) + bodySize)
        w.endObject()
    }

    private fun writeTimings(w: MinimalJsonWriter, txn: Transaction) {
        w.beginObject()
        w.name("connect").value(0)
        w.name("send").value(0)
        w.name("wait").value(txn.tookMs ?: 0L)
        w.name("receive").value(0)
        w.name("comment").value("The information described by this object is incomplete.")
        w.endObject()
    }

    private fun timingsTotal(txn: Transaction): Long = txn.tookMs ?: 0L

    private val harDateFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
    }

    private fun harTimestamp(millis: Long): String = harDateFormat.get().format(Date(millis))
}
