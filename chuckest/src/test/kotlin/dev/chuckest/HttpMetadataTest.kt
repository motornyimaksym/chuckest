package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.RetentionManager
import dev.chuckest.internal.capture.MetadataRecorder
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.model.Transaction.Status
import dev.chuckest.internal.support.hasBody
import okhttp3.CipherSuite
import okhttp3.Handshake
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.TlsVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * JVM metadata tests (T-F003, T-F004, T-F005, T-F006, T-F020, T-F022):
 * URL/host/path/scheme, duplicate + redacted headers, status/protocol,
 * duration fallbacks, TLS handshake, GraphQL detection and the bodyless
 * response rules. Pure JVM (OkHttp + Okio only); the recorder's storage
 * dispatch is exercised once to prove containment (F002/F012 invariant).
 */
class HttpMetadataTest {

    private val context = ContextWrapper(null)
    private val collector = ChuckestCollector(context, false, RetentionManager.Period.ONE_WEEK)
    private val recorder = MetadataRecorder(collector) { setOf("Authorization", "x-api-key") }

    private fun request(
        url: String,
        method: String = "GET",
        headers: Array<out Pair<String, String>> = emptyArray(),
        body: RequestBody? = null,
    ): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.addHeader(name, value) }
        return when (method) {
            "GET" -> builder.get().build()
            "HEAD" -> builder.head().build()
            else -> builder.method(method, body).build()
        }
    }

    private fun response(
        request: Request,
        code: Int = 200,
        message: String = "OK",
        protocol: Protocol = Protocol.HTTP_1_1,
        headers: Array<out Pair<String, String>> = emptyArray(),
        body: String = "",
        sentAt: Long = 0L,
        receivedAt: Long = 0L,
        handshake: Handshake? = null,
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(protocol)
            .code(code)
            .message(message)
            .body(body.toResponseBody())
        headers.forEach { (name, value) -> builder.addHeader(name, value) }
        if (sentAt > 0L) builder.sentRequestAtMillis(sentAt)
        if (receivedAt > 0L) builder.receivedResponseAtMillis(receivedAt)
        if (handshake != null) builder.handshake(handshake)
        return builder.build()
    }

    // --- F003: HTTP metadata ---

    @Test
    fun requestMetadataExtractsUrlHostPathSchemeAndMethod() {
        val req = request("https://api.example.com:8443/v2/items?limit=10&page=2")
        val tx = recorder.buildRequestTransaction(req)

        assertEquals("https://api.example.com:8443/v2/items?limit=10&page=2", tx.url)
        assertEquals("api.example.com", tx.host)
        assertEquals("/v2/items?limit=10&page=2", tx.path)
        assertEquals("https", tx.scheme)
        assertEquals("GET", tx.method)
        assertNotNull(tx.requestDate)
        assertEquals(Status.Requested, tx.status)
        assertNull(tx.responseCode)
    }

    @Test
    fun defaultPortsAreHiddenInDisplayUrl() {
        val http = recorder.buildRequestTransaction(request("http://example.com/x"))
        assertEquals("http://example.com/x", http.url)

        val httpsRoot = recorder.buildRequestTransaction(request("https://example.com/"))
        assertEquals("https://example.com", httpsRoot.url)
    }

    @Test
    fun requestHeadersPreserveOrderAndDuplicatesAndRedactCaseInsensitive() {
        val req = request(
            "https://example.invalid/a",
            headers = arrayOf(
                "Authorization" to "Bearer secret",
            "Set-Cookie" to "a=1",
            "set-cookie" to "b=2",
            "X-Api-Key" to "abc",
            "X-Plain" to "kept",
            ),
        )
        val tx = recorder.buildRequestTransaction(req)

        assertEquals(
            listOf(
                "Authorization" to "**",
                "Set-Cookie" to "a=1",
                "set-cookie" to "b=2",
                "X-Api-Key" to "**",
                "X-Plain" to "kept",
            ),
            tx.requestHeaders,
        )
        // Size mirrors the wire header count, redaction included.
        assertEquals(req.headers.byteCount(), tx.requestHeadersSize)
        // The original request headers are never mutated by capture.
        assertEquals("Bearer secret", req.header("Authorization"))
    }

    @Test
    fun postRequestRecordsContentTypeAndPayloadSize() {
        val req = request(
            "https://example.invalid/upload",
            "POST",
            arrayOf("Content-Type" to "application/json; charset=utf-8"),
            body = "hello=world".toRequestBody("application/json; charset=utf-8".toMediaType()),
        )
        val tx = recorder.buildRequestTransaction(req)

        assertEquals("application/json; charset=utf-8", tx.requestContentType)
        assertEquals(11L, tx.requestPayloadSize)
    }

    @Test
    fun unknownRequestLengthIsRecordedAsMinusOne() {
        val unknownLength = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = -1L
            override fun isOneShot() = false
            override fun isDuplex() = false
            override fun writeTo(sink: okio.BufferedSink) {
                sink.write(okio.Buffer().apply { writeUtf8("data") }, 4)
            }
        }
        val req = request("https://example.invalid/up", "POST", emptyArray(), body = unknownLength)
        val tx = recorder.buildRequestTransaction(req)

        assertEquals(-1L, tx.requestPayloadSize)
    }

    @Test
    fun responseMetadataExtractsProtocolCodeMessageAndHostIp() {
        val req = request("https://example.invalid/api")
        val res = response(req, code = 201, message = "Created", protocol = Protocol.HTTP_2)
        val tx = recorder.buildResponseTransaction(res, "203.0.113.9", recorder.buildRequestTransaction(req))

        assertEquals("h2", tx.protocol)
        assertEquals(201, tx.responseCode)
        assertEquals("Created", tx.responseMessage)
        assertEquals("203.0.113.9", tx.hostIp)
        assertEquals(Status.Complete, tx.status)
    }

    @Test
    fun failedResponseKeepsTransportErrorAndReadsAsFailed() {
        val req = request("https://example.invalid/api")
        val base = recorder.buildRequestTransaction(req)
        val tx = base.copy(error = "java.net.SocketTimeoutException: timeout")
        assertEquals(Status.Failed, tx.status)
    }

    // --- F004: time and duration ---

    @Test
    fun responseTimestampsUseTransportValuesForDuration() {
        val req = request("https://example.invalid/timed")
        val base = recorder.buildRequestTransaction(req)
        val res = response(req, sentAt = 1_000L, receivedAt = 2_500L)

        val tx = recorder.buildResponseTransaction(res, null, base)

        assertEquals(1_000L, tx.requestDate)
        assertEquals(2_500L, tx.responseDate)
        assertEquals(1_500L, tx.tookMs)
    }

    @Test
    fun responseTimestampsFallBackToLocalTimeWhenTransportUnavailable() {
        val req = request("https://example.invalid/fallback")
        val base = recorder.buildRequestTransaction(req)
        val before = System.currentTimeMillis()
        val res = response(req) // sentAt/receivedAt both 0 (Cronet bridge case)

        val tx = recorder.buildResponseTransaction(res, null, base)
        val after = System.currentTimeMillis()

        // The recorded request time survives (fallback for the Cronet bridge).
        assertEquals(base.requestDate, tx.requestDate)
        assertNotNull(tx.responseDate)
        assertTrue(tx.responseDate!! in before..after)
        // Duration is derived from the available times, never invented.
        assertEquals(tx.responseDate - base.requestDate!!, tx.tookMs)
    }

    // --- F006: TLS metadata ---

    @Test
    fun tlsMetadataIsRecordedFromTheHandshake() {
        val req = request("https://example.invalid/secure")
        val res = response(
            req,
            handshake = Handshake.get(
                TlsVersion.TLS_1_3,
                CipherSuite.TLS_AES_256_GCM_SHA384,
                emptyList(),
                emptyList(),
            ),
        )
        val tx = recorder.buildResponseTransaction(res, null, recorder.buildRequestTransaction(req))

        // Parity with upstream: stored as TLSVersion.javaName (e.g. "TLSv1.3" in OkHttp 4.12).
        assertEquals("TLSv1.3", tx.responseTlsVersion)
        assertEquals("TLS_AES_256_GCM_SHA384", tx.responseCipherSuite)
    }

    @Test
    fun plainHttpHasNoTlsMetadataAndDoesNotFail() {
        val req = request("http://example.invalid/plain")
        val res = response(req)
        val tx = recorder.buildResponseTransaction(res, null, recorder.buildRequestTransaction(req))

        assertNull(tx.responseTlsVersion)
        assertNull(tx.responseCipherSuite)
        assertFalse(tx.isSsl)
    }

    @Test
    fun responseContentTypeIsTakenFromHeaderVerbatim() {
        val req = request("https://example.invalid/ct")
        val res = response(req, headers = arrayOf("Content-Type" to "application/vnd.custom+json; charset=UTF-8"))
        val tx = recorder.buildResponseTransaction(res, null, recorder.buildRequestTransaction(req))

        assertEquals("application/vnd.custom+json; charset=UTF-8", tx.responseContentType)
    }

    @Test
    fun finalRequestHeadersReplaceTheOriginalAfterChainModification() {
        val original = request("https://example.invalid/chain", headers = arrayOf("X-Original" to "yes"))
        // A later interceptor added a header: the recorded request is the final one.
        val finalRequest = original.newBuilder().header("X-Added-Later", "late").build()
        val res = response(finalRequest, code = 200)
        val base = recorder.buildRequestTransaction(original)

        val tx = recorder.buildResponseTransaction(res, null, base)

        assertEquals(
            listOf("X-Original" to "yes", "X-Added-Later" to "late"),
            tx.requestHeaders,
        )
    }

    // --- F020: GraphQL metadata ---

    @Test
    fun graphQlOperationNameIsDetectedFromHeaderVariants() {
        val a = recorder.buildRequestTransaction(
            request("https://example.invalid/api", headers = arrayOf("graphql-operation-name" to "GetPets"))
        )
        assertEquals("GetPets", a.graphQlOperationName)
        assertTrue(a.graphQlDetected)

        val b = recorder.buildRequestTransaction(
            request("https://example.invalid/api", headers = arrayOf("X-APOLLO-OPERATION-NAME" to "MutatePet"))
        )
        assertEquals("MutatePet", b.graphQlOperationName)
        assertTrue(b.graphQlDetected)
    }

    @Test
    fun graphQlIsDetectedByPathOrHost() {
        val byPath = recorder.buildRequestTransaction(request("https://api.example.invalid/graphql"))
        assertTrue(byPath.graphQlDetected)
        assertNull(byPath.graphQlOperationName)

        val byHost = recorder.buildRequestTransaction(request("https://graphql.example.invalid/api"))
        assertTrue(byHost.graphQlDetected)
    }

    @Test
    fun restRequestIsNotMarkedAsGraphQl() {
        val tx = recorder.buildRequestTransaction(request("https://api.example.invalid/users"))
        assertFalse(tx.graphQlDetected)
        assertNull(tx.graphQlOperationName)
    }

    @Test
    fun redactedOperationNameStillMarksGraphQlDetected() {
        // Parity: the operation name is read from the REDACTED header list, so a
        // redacted header becomes "**" — non-null, hence detected (T-F020).
        val rec = MetadataRecorder(collector) { setOf("Operation-Name") }
        val tx = rec.buildRequestTransaction(
            request("https://example.invalid/gql", headers = arrayOf("Operation-Name" to "Fetch"))
        )
        assertEquals("**", tx.graphQlOperationName)
        assertTrue(tx.graphQlDetected)
    }

    // --- F022: bodyless response rules (hasBody) ---

    private fun headResponse(withContentLength: Boolean): Response {
        val req = request("https://example.invalid/head", method = "HEAD")
        val headers: Array<out Pair<String, String>> =
            if (withContentLength) arrayOf("Content-Length" to "100") else emptyArray()
        return response(req, code = 200, headers = headers)
    }

    @Test
    fun headResponseNeverHasBodyEvenWithContentLength() {
        assertFalse(headResponse(withContentLength = true).hasBody())
        assertFalse(headResponse(withContentLength = false).hasBody())
    }

    @Test
    fun twoHundredFourAndThreeOFourHaveNoBodyWithoutLengthHeaders() {
        val req = request("https://example.invalid/empty")
        assertFalse(response(req, code = 204, message = "No Content").hasBody())
        assertFalse(response(req, code = 304, message = "Not Modified").hasBody())
    }

    @Test
    fun malformedTwoHundredFourWithContentLengthHonorsHeaders() {
        val req = request("https://example.invalid/malformed")
        val res = response(req, code = 204, headers = arrayOf("Content-Length" to "100"))
        assertTrue(res.hasBody())

        val chunked304 = response(req, code = 304, headers = arrayOf("Transfer-Encoding" to "chunked"))
        assertTrue(chunked304.hasBody())
    }

    @Test
    fun twoHundredAlwaysHasBodyEvenWhenZeroLength() {
        val req = request("https://example.invalid/zero")
        val res = response(req, code = 200, body = "")
        assertTrue(res.hasBody())
    }

    @Test
    fun oneHundredContinueHasNoBodyWithoutHeaders() {
        val req = request("https://example.invalid/continue")
        assertFalse(response(req, code = 100, message = "Continue").hasBody())
    }

    // --- F002/F012 invariant: storage failure containment ---

    @Test
    fun recorderContainsSinkFailureAndCountsIt() {
        // On the JVM the collector's storage cannot be constructed (no SQLite
        // in the stubs); every dispatch fails and must be swallowed.
        val req = request("https://example.invalid/contain")
        var thrown: Throwable? = null
        try {
            recorder.recordRequest(req)
            recorder.recordResponse(response(req), null, recorder.buildRequestTransaction(req))
            recorder.recordError(IOException("boom"), recorder.buildRequestTransaction(req))
        } catch (t: Throwable) {
            thrown = t
        }

        assertNull("capture failure must never reach the caller", thrown)
        assertEquals(3, recorder.eventCount.toInt())
        assertEquals(3, recorder.captureFailureCount.toInt())
    }
}
