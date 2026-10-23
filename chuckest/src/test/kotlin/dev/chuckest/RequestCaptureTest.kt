package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.internal.capture.RequestCapture
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.BufferedSink
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * tests for bounded, non-invasive request-body capture
 * (T-F007, T-F008). Runs on the JVM with OkHttp, Okio and MockWebServer.
 * Storage dispatch fails on JVM stubs and is contained by design, so these
 * tests assert caller-, server- and metadata-observable behavior plus the
 * recorded hook ([dev.chuckest.internal.capture.MetadataRecorder.lastBuiltTransaction]).
 */
class RequestCaptureTest {

    private val context = ContextWrapper(null)
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String) = server.url(path)

    // --- start gating (F007/F008) ---

    @Test
    fun noBodyMeansNoCapture() {
        val req = Request.Builder().url("https://example.invalid/get").build()
        assertNull(RequestCapture.start(req, 250_000L))
    }

    @Test
    fun zeroBudgetMeansNoCapture() {
        val req = Request.Builder().url("https://example.invalid/post")
            .post("data".toRequestBody("text/plain".toMediaType())).build()
        assertNull(RequestCapture.start(req, 0L))
    }

    @Test
    fun oneShotBodyIsNotCaptured() {
        val oneShot = object : RequestBody() {
            override fun contentType() = "text/plain".toMediaType()
            override fun contentLength() = 1L
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.writeUtf8("x") }
        }
        val req = Request.Builder().url("https://example.invalid/post").post(oneShot).build()
        assertNull(RequestCapture.start(req, 250_000L))
    }

    @Test
    fun duplexBodyIsNotCaptured() {
        val duplex = object : RequestBody() {
            override fun contentType() = "text/plain".toMediaType()
            override fun contentLength() = -1L
            override fun isDuplex() = true
            override fun writeTo(sink: BufferedSink) { sink.writeUtf8("x") }
        }
        val req = Request.Builder().url("https://example.invalid/post").post(duplex).build()
        assertNull(RequestCapture.start(req, 250_000L))
    }

    // --- bounded tee mechanics (F007, F024) ---

    @Test
    fun smallBodyFullyCapturedAndForwarded() {
        val content = "hello world"
        val req = Request.Builder().url("https://example.invalid/post")
            .post(content.toRequestBody("text/plain".toMediaType())).build()
        val capture = RequestCapture.start(req, 250_000L)!!
        val downstream = Buffer()
        capture.request.body!!.writeTo(downstream)
        val result = capture.finish()

        assertEquals(content, downstream.readUtf8())
        assertEquals(content, String(result.rawBytes, StandardCharsets.UTF_8))
        assertEquals(content.length.toLong(), result.observedBytes)
        assertFalse(result.truncated)
        assertEquals(content, result.bodyText)
        assertFalse(result.isEncoded)
    }

    @Test
    fun captureStopsAtLimitButServerGetsAllBytes() {
        val content = "abcdefghij" // 10 bytes
        val limit = 4L
        val req = Request.Builder().url("https://example.invalid/post")
            .post(content.toRequestBody("text/plain".toMediaType())).build()
        val capture = RequestCapture.start(req, limit)!!
        val downstream = Buffer()
        capture.request.body!!.writeTo(downstream)
        val result = capture.finish()

        assertEquals(content, downstream.readUtf8())
        assertEquals("abcd", String(result.rawBytes, StandardCharsets.UTF_8))
        assertEquals(10L, result.observedBytes)
        assertTrue(result.truncated)
        assertEquals("abcd" + RequestCapture.TRUNCATION_MARKER, result.bodyText)
    }

    @Test
    fun exactBoundaryIsNotTruncated() {
        val content = "abcdefghij"
        val req = Request.Builder().url("https://example.invalid/post")
            .post(content.toRequestBody("text/plain".toMediaType())).build()
        val capture = RequestCapture.start(req, content.length.toLong())!!
        val downstream = Buffer()
        capture.request.body!!.writeTo(downstream)
        val result = capture.finish()

        assertFalse(result.truncated)
        assertEquals(content, String(result.rawBytes, StandardCharsets.UTF_8))
        assertEquals(content, result.bodyText)
    }

    @Test
    fun overflowByOneByteIsTruncated() {
        val content = "abcdefghijk" // 11 bytes
        val req = Request.Builder().url("https://example.invalid/post")
            .post(content.toRequestBody("text/plain".toMediaType())).build()
        val capture = RequestCapture.start(req, 10L)!!
        val downstream = Buffer()
        capture.request.body!!.writeTo(downstream)
        val result = capture.finish()

        assertEquals(content, downstream.readUtf8())
        assertEquals("abcdefghij", String(result.rawBytes, StandardCharsets.UTF_8))
        assertEquals(11L, result.observedBytes)
        assertTrue(result.truncated)
    }

    @Test
    fun binaryBodyIsMarkedEncodedNotText() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xFD.toByte(), 0x00)
        val req = Request.Builder().url("https://example.invalid/post")
            .post(bytes.toRequestBody("application/octet-stream".toMediaType())).build()
        val capture = RequestCapture.start(req, 250_000L)!!
        val downstream = Buffer()
        capture.request.body!!.writeTo(downstream)
        val result = capture.finish()

        assertEquals(4, result.rawBytes.size)
        assertTrue(result.isEncoded)
        assertEquals("", result.bodyText)
        assertFalse(result.truncated)
    }

    @Test
    fun emptyBodyCapturedWithZeroBytes() {
        val req = Request.Builder().url("https://example.invalid/post")
            .post("".toRequestBody("text/plain".toMediaType())).build()
        val capture = RequestCapture.start(req, 250_000L)!!
        val downstream = Buffer()
        capture.request.body!!.writeTo(downstream)
        val result = capture.finish()

        assertEquals(0L, result.observedBytes)
        assertEquals(0, result.rawBytes.size)
        assertEquals("", result.bodyText)
        assertFalse(result.isEncoded)
        assertFalse(result.truncated)
    }

    @Test
    fun declaredCharsetIsHonoured() {
        val text = "café"
        val bytes = text.toByteArray(charset("ISO-8859-1"))
        val req = Request.Builder().url("https://example.invalid/post")
            .post(bytes.toRequestBody("text/plain; charset=iso-8859-1".toMediaType())).build()
        val capture = RequestCapture.start(req, 250_000L)!!
        val downstream = Buffer()
        capture.request.body!!.writeTo(downstream)
        val result = capture.finish()

        assertFalse(result.isEncoded)
        assertEquals(text, result.bodyText)
    }

    // --- decodeBody unit behavior (F007) ---

    @Test
    fun decodeBodyFallsBackToUtf8WhenNoCharset() {
        val (text, encoded) = RequestCapture.decodeBody("plain".toByteArray(StandardCharsets.UTF_8), "application/json")
        assertFalse(encoded)
        assertEquals("plain", text)
    }

    @Test
    fun decodeBodyEmptyReturnsEmptyText() {
        val (text, encoded) = RequestCapture.decodeBody(ByteArray(0), null)
        assertFalse(encoded)
        assertEquals("", text)
    }

    @Test
    fun decodeBodyMalformedBytesAreEncoded() {
        val (text, encoded) = RequestCapture.decodeBody(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), "text/plain")
        assertTrue(encoded)
        assertEquals("", text)
    }

    // --- interceptor integration: single write + server parity (T-F007) ---

    /** RequestBody that fails if written more than once (T-F007 "count writeTo calls"). */
    class CountingBody(private val content: String) : RequestBody() {
        val writeCalls = AtomicInteger(0)
        override fun contentType() = "text/plain".toMediaType()
        override fun contentLength() = content.toByteArray(StandardCharsets.UTF_8).size.toLong()
        override fun isOneShot() = false
        override fun isDuplex() = false
        override fun writeTo(sink: BufferedSink) {
            if (writeCalls.incrementAndGet() > 1) throw IOException("request body written more than once")
            sink.writeUtf8(content)
        }
    }

    @Test
    fun repeatableBodyWrittenExactlyOnceAndServerGetsFullBody() {
        server.enqueue(MockResponse().setBody("ok").addHeader("Content-Type", "text/plain"))
        val body = CountingBody("payload-bytes-123")
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/post")).post(body).build()
        ).execute()

        assertEquals(200, response.code)
        assertEquals("ok", response.body!!.string())
        assertEquals("payload-bytes-123", server.takeRequest().body.readUtf8())
        assertEquals("body must be executed exactly once", 1, body.writeCalls.get())

        // The recorded transaction carries the decoded body and the response.
        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertEquals("payload-bytes-123", tx!!.requestBody)
        assertFalse(tx.isRequestBodyEncoded)
        assertEquals(200, tx.responseCode)
    }

    @Test
    fun oversizedBodyTruncatedInCaptureButServerGetsFullBody() {
        server.enqueue(MockResponse().setBody("ok"))
        val content = "0123456789" // 10 bytes
        val body = CountingBody(content)
        val interceptor = ChuckestInterceptor.Builder(context).maxContentLength(5L).build()
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/big")).post(body).build()
        ).execute()

        assertEquals(200, response.code)
        assertEquals(content, server.takeRequest().body.readUtf8())
        assertEquals(1, body.writeCalls.get())

        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        // Only the first 5 bytes are captured; the decoded text is truncated-marked.
        assertTrue(tx.requestBody!!.startsWith("01234"))
        assertTrue(tx.requestBody!!.endsWith(RequestCapture.TRUNCATION_MARKER))
    }

    @Test
    fun requestBodyWriteFailurePropagatesOriginalError() {
        val failingBody = object : RequestBody() {
            override fun contentType() = "text/plain".toMediaType()
            override fun contentLength() = 5L
            override fun isOneShot() = false
            override fun isDuplex() = false
            override fun writeTo(sink: BufferedSink) { throw IOException("body write failed") }
        }
        server.enqueue(MockResponse().setBody("ok"))
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val failure = runCatching {
            client.newCall(
                Request.Builder().url(url("/writefail")).post(failingBody).build()
            ).execute()
        }.exceptionOrNull()

        assertTrue("original write failure must reach the caller", failure is IOException)
        // A failed request still produces a request + terminal error event.
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        assertNotNull(interceptor.metadataRecorder.lastBuiltTransaction?.error)
    }

    @Test
    fun oneShotBodyIsNotConsumedAndLeavesNoBodyInRecord() {
        server.enqueue(MockResponse().setBody("ok"))
        val oneShot = object : RequestBody() {
            override fun contentType() = "text/plain".toMediaType()
            override fun contentLength() = 3L
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.writeUtf8("abc") }
        }
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/oneshot")).post(oneShot).build()
        ).execute()

        assertEquals(200, response.code)
        assertEquals("abc", server.takeRequest().body.readUtf8())
        // No body capture: recorded body is null, and no extra capture event.
        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertNull(tx!!.requestBody)
    }
}
