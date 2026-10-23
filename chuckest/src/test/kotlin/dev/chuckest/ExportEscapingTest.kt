package dev.chuckest

import dev.chuckest.internal.export.CurlExporter
import dev.chuckest.internal.export.HarExporter
import dev.chuckest.internal.export.LogExporter
import dev.chuckest.internal.model.Transaction
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the exporters (F050–F054): cURL shell escaping, log
 * structure, HAR 1.2 schema/field mapping and omission/null behavior.
 */
class ExportEscapingTest {

    private fun txn(
        method: String = "POST",
        url: String? = "https://example.com/search?q=hello+world&tag=a&tag=b",
        protocol: String? = "http/1.1",
        requestHeaders: List<Pair<String, String>> = listOf("Accept-Encoding" to "gzip, br"),
        requestBody: String? = """{"q":"a b 'c'"}""",
        requestContentType: String? = "application/json",
        requestHeadersSize: Long? = 120L,
        requestPayloadSize: Long? = 21L,
        responseCode: Int? = 200,
        responseMessage: String? = "OK",
        responseHeaders: List<Pair<String, String>> = listOf("Content-Type" to "application/json"),
        responseHeadersSize: Long? = 60L,
        responsePayloadSize: Long? = 5L,
        responseBody: String? = """{"ok":true}""",
        responseContentType: String? = "application/json",
        tookMs: Long? = 150L,
        requestDate: Long? = 1_700_000_000_000L,
        hostIp: String? = "93.184.216.34",
        scheme: String? = "https",
    ) = Transaction(
        requestDate = requestDate,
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
        responsePayloadSize = responsePayloadSize,
        responseContentType = responseContentType,
        responseHeaders = responseHeaders,
        responseHeadersSize = responseHeadersSize,
        responseBody = responseBody,
    )

    // ------------------------------------------------------------------
    // F052: cURL
    // ------------------------------------------------------------------

    @Test
    fun curlQuotesHeadersAsSingleShellArguments() {
        val curl = CurlExporter.toCurl(txn(requestHeaders = listOf("X-Weird" to "a\"b\\c\$d`e")))
        assertTrue(curl.contains("--header 'X-Weird: a\"b\\c\$d`e'"))
    }

    @Test
    fun curlQuotesBodyForPosixShell() {
        val curl = CurlExporter.toCurl(txn(requestBody = "it's \"fine\"\nnext"))
        assertTrue(curl.contains("--data-binary 'it'\"'\"'s \"fine\"\nnext'"))
    }

    @Test
    fun curlAddsCompressedFlagWhenAcceptEncodingAdvertisesGzipOrBr() {
        assertTrue(CurlExporter.toCurl(txn(requestHeaders = listOf("Accept-Encoding" to "gzip, br"))).contains("--compressed"))
        assertTrue(CurlExporter.toCurl(txn(requestHeaders = listOf("Accept-Encoding" to "br"))).contains("--compressed"))
        assertFalse(CurlExporter.toCurl(txn(requestHeaders = listOf("Accept-Encoding" to "g"))).contains("--compressed"))
        assertFalse(CurlExporter.toCurl(txn(requestHeaders = emptyList())).contains("--compressed"))
    }

    @Test
    fun curlUsesEncodedUrlAndMethod() {
        val curl = CurlExporter.toCurl(txn())
        assertTrue(curl.startsWith("curl --request 'POST' "))
        assertTrue(curl.endsWith(" -- 'https://example.com/search?q=hello+world&tag=a&tag=b'"))
    }

    // ------------------------------------------------------------------
    // F050/F051: log text
    // ------------------------------------------------------------------

    @Test
    fun logSingleContainsSectionsAndRedactedHeaders() {
        val t = txn(requestHeaders = listOf("Authorization" to "**"), responseHeaders = listOf("Set-Cookie" to "**"))
        val log = LogExporter.formatSingle(t)
        // Default display mode is decoded (upstream list export uses encodeUrls=false).
        assertTrue(log.contains("URL: https://example.com/search?q=hello world&tag=a&tag=b"))
        assertTrue(log.contains("Method: POST"))
        assertTrue(log.contains("Status: 200 OK"))
        assertTrue(log.contains("SSL: Yes"))
        assertTrue(log.contains("Duration: 150 ms"))
        assertTrue(log.contains("---------- Request ----------"))
        assertTrue(log.contains("Authorization: **"))
        assertTrue(log.contains("---------- Response ----------"))
        assertTrue(log.contains("Set-Cookie: **"))
        assertFalse(log.contains("secret"))
    }

    @Test
    fun logListJoinsTransactionsWithSeparators() {
        val log = LogExporter.formatList(listOf(txn(), txn(method = "GET")))
        assertTrue(log.startsWith(LogExporter.EXPORT_PREFIX))
        assertTrue(log.endsWith(LogExporter.EXPORT_POSTFIX + "\n"))
        assertTrue(log.contains(LogExporter.EXPORT_SEPARATOR))
        assertTrue(log.contains("curl -X POST ").not()) // log format never contains curl
    }

    // ------------------------------------------------------------------
    // F053/F054: HAR 1.2
    // ------------------------------------------------------------------

    @Test
    fun harLogShellAndEntriesAreValid() {
        val json = JSONObject(HarExporter.harJson(listOf(txn()), "Chuckest", "0.1.0"))
        val log = json.getJSONObject("log")
        assertEquals("1.2", log.getString("version"))
        assertEquals("Chuckest", log.getJSONObject("creator").getString("name"))
        assertEquals("0.1.0", log.getJSONObject("creator").getString("version"))
        assertEquals(1, log.getJSONArray("entries").length())
    }

    @Test
    fun harEntryMapsTransactionFields() {
        val entry = JSONObject(
            HarExporter.harJson(listOf(txn()), "Chuckest", "0.1.0"),
        ).getJSONObject("log").getJSONArray("entries").getJSONObject(0)

        assertEquals("2023-11-14T22:13:20.000Z", entry.getString("startedDateTime"))
        assertEquals(150L, entry.getLong("time"))

        val request = entry.getJSONObject("request")
        assertEquals("POST", request.getString("method"))
        assertEquals("https://example.com/search?q=hello+world&tag=a&tag=b", request.getString("url"))
        assertEquals("http/1.1", request.getString("httpVersion"))
        assertEquals(1, request.getJSONArray("headers").length())
        assertEquals("Accept-Encoding", request.getJSONArray("headers").getJSONObject(0).getString("name"))
        val query = request.getJSONArray("queryString")
        assertEquals(3, query.length())
        assertEquals("q", query.getJSONObject(0).getString("name"))
        assertEquals("hello world", query.getJSONObject(0).getString("value"))
        assertEquals("tag", query.getJSONObject(2).getString("name"))
        assertEquals("application/json", request.getJSONObject("postData").getString("mimeType"))
        assertEquals("""{"q":"a b 'c'"}""", request.getJSONObject("postData").getString("text"))
        assertEquals(120L, request.getLong("headersSize"))
        assertEquals(21L, request.getLong("bodySize"))
        assertEquals(141L, request.getLong("totalSize"))

        val response = entry.getJSONObject("response")
        assertEquals(200, response.getInt("status"))
        assertEquals("OK", response.getString("statusText"))
        assertEquals(1, response.getJSONArray("headers").length())
        assertEquals(5L, response.getJSONObject("content").getLong("size"))
        assertEquals("application/json", response.getJSONObject("content").getString("mimeType"))
        assertEquals("""{"ok":true}""", response.getJSONObject("content").getString("text"))
        assertEquals(60L, response.getLong("headersSize"))
        assertEquals(5L, response.getLong("bodySize"))
        assertEquals(65L, response.getLong("totalSize"))

        val timings = entry.getJSONObject("timings")
        assertEquals(150L, timings.getLong("wait"))
        assertEquals(0, timings.getInt("connect"))
        assertEquals(0, timings.getInt("send"))
        assertEquals(0, timings.getInt("receive"))

        assertEquals("93.184.216.34", entry.getString("serverIPAddress"))
    }

    @Test
    fun harOmitsNullOptionalAndMapsEmptyResponseContent() {
        val t = txn(
            url = "https://example.com/plain",
            requestPayloadSize = null,
            responsePayloadSize = null,
            responseBody = null,
            hostIp = null,
            tookMs = null,
        )
        val entry = JSONObject(
            HarExporter.harJson(listOf(t), "Chuckest", "0.1.0"),
        ).getJSONObject("log").getJSONArray("entries").getJSONObject(0)
        val request = entry.getJSONObject("request")
        assertFalse("postData omitted when requestPayloadSize null", request.has("postData"))
        assertEquals(0L, request.getLong("bodySize"))
        val response = entry.getJSONObject("response")
        val content = response.getJSONObject("content")
        assertEquals("EMPTY content replaced", 0L, content.getLong("size"))
        assertEquals("text/plain", content.getString("mimeType"))
        assertEquals("", content.getString("text"))
        assertFalse("serverIPAddress omitted when hostIp null", entry.has("serverIPAddress"))
        assertEquals(0L, entry.getLong("time"))
        assertEquals("https://example.com/plain", request.getString("url"))
    }

    @Test
    fun harTimestampUsesUtcIso8601() {
        val entry = JSONObject(
            HarExporter.harJson(listOf(txn(requestDate = 1_700_000_000_000L)), "Chuckest", "0.1.0"),
        ).getJSONObject("log").getJSONArray("entries").getJSONObject(0)
        // 2023-11-14T22:13:20Z
        assertEquals("2023-11-14T22:13:20.000Z", entry.getString("startedDateTime"))
    }

    @Test
    fun harJsonEscapesQuotesAndUnicode() {
        val evil = txn(
            requestBody = """{"s":"a\"b\u0001c"}""",
            responseBody = null,
        )
        val json = HarExporter.harJson(listOf(evil), "Chuckest", "0.1.0")
        assertFalse("raw control char must be escaped", json.contains("\u0001"))
        val text = JSONObject(json).getJSONObject("log").getJSONArray("entries")
            .getJSONObject(0).getJSONObject("request").getJSONObject("postData").getString("text")
        assertEquals("""{"s":"a\"b\u0001c"}""", text)
    }

    @Test
    fun harEntriesAreArrayForMultipleTransactions() {
        val json = JSONObject(HarExporter.harJson(listOf(txn(), txn(method = "GET")), "Chuckest", "0.1.0"))
        val entries = json.getJSONObject("log").getJSONArray("entries")
        assertEquals(2, entries.length())
        assertEquals("POST", entries.getJSONObject(0).getJSONObject("request").getString("method"))
        assertEquals("GET", entries.getJSONObject(1).getJSONObject("request").getString("method"))
    }
}
