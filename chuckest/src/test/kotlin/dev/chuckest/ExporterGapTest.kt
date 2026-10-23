package dev.chuckest

import dev.chuckest.internal.export.CurlExporter
import dev.chuckest.internal.export.HarExporter
import dev.chuckest.internal.export.LogExporter
import dev.chuckest.internal.model.Transaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Edge/branch coverage for the exporters : pending/failed/empty states,
 * missing optional fields, unparseable URLs and null prote.
 */
class ExporterGapTest {

    private fun txn(
        method: String? = "GET",
        url: String? = "http://localhost/x?q=1",
        protocol: String? = "http/1.1",
        requestHeaders: List<Pair<String, String>>? = emptyList(),
        requestBody: String? = null,
        requestContentType: String? = null,
        requestHeadersSize: Long? = 0L,
        requestPayloadSize: Long? = 0L,
        responseCode: Int? = null,
        responseMessage: String? = null,
        error: String? = null,
        responseHeaders: List<Pair<String, String>>? = emptyList(),
        responseHeadersSize: Long? = null,
        responsePayloadSize: Long? = null,
        responseBody: String? = null,
        responseContentType: String? = null,
        tookMs: Long? = null,
        requestDate: Long? = null,
        responseDate: Long? = null,
        hostIp: String? = null,
        scheme: String? = "http",
    ) = Transaction(
        requestDate = requestDate,
        responseDate = responseDate,
        tookMs = tookMs,
        protocol = protocol,
        method = method,
        url = url,
        scheme = scheme,
        hostIp = hostIp,
        requestPayloadSize = requestPayloadSize,
        requestContentType = requestContentType,
        requestHeaders = requestHeaders,
        requestHeadersSize = requestHeadersSize,
        requestBody = requestBody,
        responseCode = responseCode,
        responseMessage = responseMessage,
        error = error,
        responsePayloadSize = responsePayloadSize,
        responseContentType = responseContentType,
        responseHeaders = responseHeaders,
        responseHeadersSize = responseHeadersSize,
        responseBody = responseBody,
    )

    // ---- Log ----

    @Test
    fun logPendingFailedAndNullStates() {
        val pending = LogExporter.formatSingle(txn())
        assertTrue(pending.contains("Status: Pending"))
        assertTrue(pending.contains("Request size: 0 B"))

        val failed = LogExporter.formatSingle(txn(error = "java.net.ConnectException"))
        assertTrue(failed.contains("Failed: java.net.ConnectException"))
        assertTrue(failed.contains("Response size: 0 B"))

        val noDates = LogExporter.formatSingle(txn(tookMs = null, requestDate = null, responseDate = null))
        assertFalse(noDates.contains("Request time:"))
        assertFalse(noDates.contains("Duration:"))

        val nullHeaders = LogExporter.formatSingle(txn(requestHeaders = null, responseHeaders = null))
        assertTrue(nullHeaders.contains("Body is empty"))

        val omitted = LogExporter.formatSingle(
            txn(error = null, responseCode = 200, responseBody = null, responsePayloadSize = 3L),
        )
        assertTrue(omitted.contains("Body is empty"))
    }

    @Test
    fun logEncodedBodyShowsOmitted() {
        val out = LogExporter.formatSingle(txn().copy(isResponseBodyEncoded = true))
        assertTrue(out.contains("Body omitted (binary/encoded)"))
    }

    // ---- Curl ----

    @Test
    fun curlEdgeStates() {
        val noHeadersBody = CurlExporter.toCurl(txn(method = null, requestBody = "x", requestHeaders = null))
        assertEquals("curl --request '' --data-binary 'x' -- 'http://localhost/x?q=1'", noHeadersBody)

        val unparseable = CurlExporter.toCurl(txn(url = "not a url", requestBody = null))
        assertTrue(unparseable.endsWith("'not a url'"))

        val blankBody = CurlExporter.toCurl(txn(requestBody = ""))
        assertFalse(blankBody.contains("--data"))
    }

    // ---- HAR ----

    @Test
    fun harMissingOptionalsAreOmitted() {
        val json = HarExporter.harJson(listOf(txn()), "Chuckest", "0.1.0")
        // null requestDate -> no startedDateTime; null responseCode -> status 0; empty content.
        assertFalse(json.contains("startedDateTime"))
        assertTrue(json.contains("\"status\":0"))
        assertTrue(json.contains("\"mimeType\":\"text/plain\""))
        assertFalse(json.contains("serverIPAddress"))
        assertTrue(json.contains("\"time\":0"))
    }

    @Test
    fun har304TreatsBodyAsZero() {
        val json = HarExporter.harJson(
            listOf(txn(responseCode = 304, responsePayloadSize = 42L, responseHeadersSize = 5L)),
            "Chuckest",
            "0.1.0",
        )
        assertTrue(json.contains("\"status\":304"))
        assertTrue(json.contains("\"bodySize\":0"))
        assertTrue(json.contains("\"totalSize\":5"))
    }

    @Test
    fun harRepeatedQueryKeysSurvive() {
        val json = HarExporter.harJson(
            listOf(txn(url = "http://localhost/q?a=1&a=2&b=3")),
            "Chuckest",
            "0.1.0",
        )
        val count = Regex("\"name\":\"a\"").findAll(json).count()
        assertEquals(2, count)
    }
}
