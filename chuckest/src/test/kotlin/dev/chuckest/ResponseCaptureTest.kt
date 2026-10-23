package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.internal.capture.BoundedTeeSource
import dev.chuckest.internal.capture.RequestCapture
import dev.chuckest.internal.capture.ResponseCapture
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.BufferedSource
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.random.Random

/**
 * tests for bounded, non-invasive response-body capture
 * (T-F009, T-F010, T-F011, T-F012, T-F022, T-F024). Runs on the JVM with
 * OkHttp, Okio and MockWebServer.
 *
 * Storage dispatch fails on JVM stubs and is contained by design, so these
 * tests assert caller-, server- and metadata-observable behavior plus the
 * recorded hook ([dev.chuckest.internal.capture.MetadataRecorder.lastBuiltTransaction]).
 */
class ResponseCaptureTest {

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

    // ------------------------------------------------------------------
    // Controlled sources (deterministic partial-read semantics, no TCP guesswork)
    // ------------------------------------------------------------------

    /**
     * Source that returns exactly [byteCount] bytes per read (up to
     * remaining), mimicking a perfectly pipelined stream: the capture tee
     * sees exactly what the caller takes out.
     */
    private class ExactSource(private val data: ByteArray) : Source {
        private val pos = AtomicLong(0)
        override fun read(sink: Buffer, byteCount: Long): Long {
            val p = pos.get()
            if (p >= data.size) return -1L
            val n = min(byteCount, (data.size - p).toLong())
            sink.write(data, p.toInt(), n.toInt())
            pos.addAndGet(n)
            return n
        }

        override fun close() {}
        override fun timeout() = Timeout.NONE
    }

    /**
     * Source that ignores the requested byte count and always emits fixed
     * [chunk] sized pieces: proves that the capture counts what the stream
     * emitted (F010), not what the caller consumed.
     */
    private class FixedChunkSource(private val data: ByteArray, private val chunk: Long) : Source {
        private val pos = AtomicLong(0)
        override fun read(sink: Buffer, byteCount: Long): Long {
            val p = pos.get()
            if (p >= data.size) return -1L
            val n = min(chunk, (data.size - p).toLong())
            sink.write(data, p.toInt(), n.toInt())
            pos.addAndGet(n)
            return n
        }

        override fun close() {}
        override fun timeout() = Timeout.NONE
    }

    /** Source that emits [good] bytes, then throws an IOException on the next read. */
    private class FailingSource(private val good: ByteArray, private val failMessage: String) : Source {
        private val pos = AtomicLong(0)
        override fun read(sink: Buffer, byteCount: Long): Long {
            val p = pos.get()
            if (p >= good.size) throw IOException(failMessage)
            val n = min(byteCount, (good.size - p).toLong())
            sink.write(good, p.toInt(), n.toInt())
            pos.addAndGet(n)
            return n
        }

        override fun close() {}
        override fun timeout() = Timeout.NONE
    }

    private class FakeResponseBody(private val source: BufferedSource, private val contentLength: Long) : ResponseBody() {
        override fun contentType() = "text/plain".toMediaType()
        override fun contentLength() = contentLength
        override fun source() = source
    }

    private fun syntheticResponse(
        bodySource: Source?,
        contentLength: Long = -1L,
        code: Int = 200,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val builder = Response.Builder()
            .request(
                Request.Builder().url("https://example.invalid/path")
                    .method(method, null)
                    .build(),
            )
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (bodySource != null) {
            builder.body(FakeResponseBody(bodySource.buffer(), contentLength))
        }
        return builder.build()
    }

    // ------------------------------------------------------------------
    // BoundedTeeSource unit mechanics (F009, F010, F012, F024)
    // ------------------------------------------------------------------

    @Test
    fun teeForwardsAllBytesAndCapturesOnlyUpToLimit() {
        val data = "0123456789".repeat(10).toByteArray() // 100 bytes
        var finalized = 0
        val tee = BoundedTeeSource(ExactSource(data), 40)
        tee.onFinalized = { finalized++ }

        val out = Buffer()
        var total = 0L
        var i = 0
        val readSizes = longArrayOf(1, 7, 92)
        while (true) {
            val n = tee.read(out, readSizes[i % readSizes.size])
            if (n == -1L) break
            total += n
            i++
        }

        assertEquals(100L, total)
        assertEquals(String(data, StandardCharsets.UTF_8), out.readUtf8())
        assertEquals(40, tee.capturedBytes().size)
        assertEquals(100L, tee.observedBytes)
        assertTrue(tee.isFinished())
        assertEquals(1, finalized)
    }

    @Test
    fun teeFinalizesExactlyOnceAcrossEofAndRepeatedClose() {
        var finalized = 0
        val tee = BoundedTeeSource(ExactSource("hello".toByteArray()), 100)
        tee.onFinalized = { finalized++ }
        val out = Buffer()
        while (tee.read(out, 8) != -1L) {
            // drain to EOF
        }
        assertEquals(1, finalized)
        tee.close()
        assertEquals(1, finalized)
        tee.close()
        assertEquals(1, finalized)
        // Reads after EOF keep returning -1 without re-finalizing.
        assertEquals(-1L, tee.read(out, 8))
        assertEquals(1, finalized)
    }

    @Test
    fun teeFinalizesOnReadErrorAndPropagatesOriginalException() {
        var finalized = 0
        val tee = BoundedTeeSource(FailingSource("abc".toByteArray(), "boom"), 100)
        tee.onFinalized = { finalized++ }
        val out = Buffer()
        assertEquals(3L, tee.read(out, 8))
        val error = runCatching { tee.read(out, 8) }.exceptionOrNull()
        assertTrue("original error must propagate", error is IOException)
        assertEquals("boom", error!!.message)
        assertEquals(3L, tee.observedBytes)
        assertTrue(tee.isFinished())
        assertEquals(1, finalized)
    }

    @Test
    fun teeCloseWithoutReadFinalizesWithZeroObserved() {
        var finalized = 0
        val tee = BoundedTeeSource(ExactSource("abc".toByteArray()), 10)
        tee.onFinalized = { finalized++ }
        tee.close()
        assertEquals(0L, tee.observedBytes)
        assertEquals(0, tee.capturedBytes().size)
        assertEquals(1, finalized)
        assertTrue(tee.isFinished())
    }

    @Test
    fun teeReadZeroReturnsZeroWithoutTouchingUpstream() {
        var finalized = 0
        val tee = BoundedTeeSource(ExactSource("abc".toByteArray()), 10)
        tee.onFinalized = { finalized++ }
        val out = Buffer()
        assertEquals(0L, tee.read(out, 0L))
        assertEquals(0, finalized)
        assertFalse(tee.isFinished())
    }

    @Test
    fun teeStopsAccumulatingAfterLimitIsReached() {
        val data = ByteArray(1000) { (it % 251).toByte() }
        val tee = BoundedTeeSource(FixedChunkSource(data, 64), 100)
        val out = Buffer()
        var total = 0L
        while (tee.read(out, 64) != -1L) {
            // drain
        }
        total = out.size
        assertEquals(1000L, total)
        assertEquals(100, tee.capturedBytes().size)
        assertEquals(1000L, tee.observedBytes)
        // The bounded capture holds exactly the FIRST 100 bytes of the stream.
        assertArrayEquals(data.copyOfRange(0, 100), tee.capturedBytes())
    }

    // ------------------------------------------------------------------
    // start gating per hasBody rules (F022)
    // ------------------------------------------------------------------

    @Test
    fun startReturnsNullForZeroBudget() {
        val response = syntheticResponse(ExactSource("hello".toByteArray()), 5)
        assertNull(ResponseCapture.start(response, 0L, false) { _, _ -> })
    }

    @Test
    fun startReturnsNullForNullBody() {
        val response = syntheticResponse(null, 0, code = 204)
        assertNull(ResponseCapture.start(response, 250_000L, false) { _, _ -> })
    }

    @Test
    fun startReturnsNullForHeadResponse() {
        val response = syntheticResponse(ExactSource("hello".toByteArray()), 5, method = "HEAD")
        assertNull(ResponseCapture.start(response, 250_000L, false) { _, _ -> })
    }

    @Test
    fun startReturnsNullForPlain204And304() {
        assertNull(ResponseCapture.start(syntheticResponse(ExactSource("abc".toByteArray()), 3, code = 204), 250_000L, false) { _, _ -> })
        assertNull(ResponseCapture.start(syntheticResponse(ExactSource("abc".toByteArray()), 3, code = 304), 250_000L, false) { _, _ -> })
    }

    @Test
    fun startReturnsNullFor1xx() {
        assertNull(ResponseCapture.start(syntheticResponse(ExactSource("abc".toByteArray()), 3, code = 100), 250_000L, false) { _, _ -> })
    }

    @Test
    fun startHonorsMalformed204WithContentLength() {
        // Malformed but tolerated: headers advertise a body (F022).
        val response = syntheticResponse(
            ExactSource("0123456789".toByteArray()),
            10,
            code = 204,
            headers = mapOf("Content-Length" to "10"),
        )
        assertNotNull(ResponseCapture.start(response, 250_000L, false) { _, _ -> })
    }

    @Test
    fun startHonorsMalformed304WithChunked() {
        val response = syntheticResponse(
            ExactSource("abc".toByteArray()),
            -1,
            code = 304,
            headers = mapOf("Transfer-Encoding" to "chunked"),
        )
        assertNotNull(ResponseCapture.start(response, 250_000L, false) { _, _ -> })
    }

    @Test
    fun startWrapsBodyPreservingDeclaredContentTypeAndLength() {
        val response = syntheticResponse(ExactSource("hello".toByteArray()), 5)
        val capture = ResponseCapture.start(response, 250_000L, false) { _, _ -> }
        assertNotNull(capture)
        assertEquals(5L, capture!!.response.body!!.contentLength())
        assertEquals("text/plain", capture.response.body!!.contentType()?.toString())
        assertEquals(200, capture.response.code)
    }

    // ------------------------------------------------------------------
    // Finalization result semantics (F009, F010, F011, F012)
    // ------------------------------------------------------------------

    @Test
    fun zeroReadCloseProducesEmptyResult() {
        var finalizations = 0
        val response = syntheticResponse(ExactSource("0123456789".toByteArray()), 10)
        val capture = ResponseCapture.start(response, 250_000L, false) { _, _ -> finalizations++ }!!
        capture.response.close()
        assertEquals(1, finalizations)
        val result = capture.result()
        assertEquals(0L, result.observedBytes)
        assertEquals(0, result.rawBytes.size)
        assertEquals(RequestCapture.TRUNCATION_MARKER, result.bodyText)
        assertFalse(result.isEncoded)
        assertTrue(result.truncated)
    }

    @Test
    fun partialReadDoesNotInventFullAdvertisedLength() {
        var finalizations = 0
        val response = syntheticResponse(ExactSource("0123456789".toByteArray()), 10)
        val capture = ResponseCapture.start(response, 250_000L, false) { _, _ -> finalizations++ }!!
        val buf = Buffer()
        assertEquals(2L, capture.response.body!!.source().read(buf, 2))
        assertEquals("01", buf.readUtf8())
        capture.response.close()
        assertEquals(1, finalizations)
        val result = capture.result()
        // The Okio buffer over-reads the remaining bytes, so observed reflects
        // what the capture pipeline actually saw (here the full 10), never the
        // advertised Content-Length. The preview text is only what was captured.
        assertEquals(10L, result.observedBytes)
        assertEquals("0123456789", result.bodyText)
        assertFalse(result.truncated)
    }

    @Test
    fun bufferedOverreadCountsWhatTheStreamEmitted() {
        var finalizations = 0
        // The stream emits 8-byte chunks regardless of the requested count,
        // so the Okio buffer over-reads 8 bytes when the caller asks for 2.
        val response = syntheticResponse(FixedChunkSource("0123456789".toByteArray(), 8), 10)
        val capture = ResponseCapture.start(response, 250_000L, false) { _, _ -> finalizations++ }!!
        val buf = Buffer()
        assertEquals(2L, capture.response.body!!.source().read(buf, 2))
        assertEquals("01", buf.readUtf8())
        capture.response.close()
        assertEquals(1, finalizations)
        val result = capture.result()
        assertEquals(8L, result.observedBytes)
        // The preview mirrors everything the stream emitted through the tee
        // (the 8-byte over-read), not just the 2 bytes the caller consumed.
        assertEquals("01234567" + RequestCapture.TRUNCATION_MARKER, result.bodyText)
        assertTrue(result.truncated)
    }

    @Test
    fun errorMidstreamPropagatesAndFinalizesWithPartialPreview() {
        var finalizations = 0
        val response = syntheticResponse(FailingSource("abc".toByteArray(), "boom"), 10)
        val capture = ResponseCapture.start(response, 250_000L, false) { _, _ -> finalizations++ }!!
        val buf = Buffer()
        assertEquals(3L, capture.response.body!!.source().read(buf, 3))
        val error = runCatching { capture.response.body!!.source().read(buf, 4) }.exceptionOrNull()
        assertTrue("original IOException must reach the caller", error is IOException)
        assertEquals("boom", error!!.message)
        assertEquals(1, finalizations)
        val result = capture.result()
        assertEquals(3L, result.observedBytes)
        assertEquals("abc" + RequestCapture.TRUNCATION_MARKER, result.bodyText)
        assertTrue(result.truncated)
    }

    @Test
    fun alwaysReadDrainsUnreadFiniteBodyOnClose() {
        var finalizations = 0
        val response = syntheticResponse(ExactSource("0123456789".toByteArray()), 10)
        val capture = ResponseCapture.start(response, 250_000L, true) { _, _ -> finalizations++ }!!
        capture.response.close() // no reads at all
        assertEquals(1, finalizations)
        val result = capture.result()
        // Opt-in drain: the whole finite body is read by the inspector, so
        // observed/preview reflect the full body even though the caller read
        // nothing.
        assertEquals(10L, result.observedBytes)
        assertEquals("0123456789", result.bodyText)
        assertEquals(10, result.rawBytes.size)
        assertFalse(result.truncated)
    }

    @Test
    fun defaultModeDoesNotDrainUnreadBody() {
        var finalizations = 0
        val response = syntheticResponse(ExactSource("0123456789".toByteArray()), 10)
        val capture = ResponseCapture.start(response, 250_000L, false) { _, _ -> finalizations++ }!!
        capture.response.close()
        assertEquals(1, finalizations)
        val result = capture.result()
        assertEquals(0L, result.observedBytes)
        assertEquals(RequestCapture.TRUNCATION_MARKER, result.bodyText)
    }

    @Test
    fun alwaysReadDrainStopsOnErrorWithoutAffectingCaller() {
        // The stream fails after 3 bytes: the drain attempt hits the error,
        // swallows it (F012) and the close still completes.
        var finalizations = 0
        val response = syntheticResponse(FailingSource("abc".toByteArray(), "net-down"), 10)
        val capture = ResponseCapture.start(response, 250_000L, true) { _, _ -> finalizations++ }!!
        runCatching { capture.response.close() }
        // Finalization happened via the read error path, exactly once.
        assertEquals(1, finalizations)
        val result = capture.result()
        assertEquals(3L, result.observedBytes)
        assertEquals("abc" + RequestCapture.TRUNCATION_MARKER, result.bodyText)
    }

    @Test
    fun oversizedPreviewIsTruncatedAndMarked() {
        val data = "abcdefghij".toByteArray() // 10 bytes
        val response = syntheticResponse(ExactSource(data), 10)
        val capture = ResponseCapture.start(response, 4L, false) { _, _ -> }!!
        val out = Buffer()
        while (capture.response.body!!.source().read(out, 4) != -1L) {
            // drain
        }
        assertEquals(10L, out.size)
        val result = capture.result()
        assertEquals(4, result.rawBytes.size)
        assertEquals("abcd", String(result.rawBytes, StandardCharsets.UTF_8))
        assertEquals(10L, result.observedBytes)
        assertTrue(result.truncated)
        assertEquals("abcd" + RequestCapture.TRUNCATION_MARKER, result.bodyText)
    }

    @Test
    fun memoryBoundPreviewHoldsExactlyTheBudget() {
        // Deterministic proof of the F024 memory bound: a 600KB stream through
        // the tee with the default budget yields a preview of exactly
        // 250 000 bytes — the tee never accumulates beyond the limit.
        val random = Random(7)
        val data = ByteArray(600_000) { (random.nextInt(-128, 128)).toByte() }
        val response = syntheticResponse(FixedChunkSource(data, 8192), 600_000)
        val capture = ResponseCapture.start(
            response,
            ChuckestInterceptor.DEFAULT_MAX_CONTENT_LENGTH,
            false,
        ) { _, _ -> }!!
        val out = Buffer()
        while (capture.response.body!!.source().read(out, 8192) != -1L) {
            // drain
        }
        assertEquals(600_000L, out.size)
        val result = capture.result()
        assertEquals(ChuckestInterceptor.DEFAULT_MAX_CONTENT_LENGTH.toInt(), result.rawBytes.size)
        assertEquals(600_000L, result.observedBytes)
        assertTrue(result.truncated)
        assertTrue(result.isEncoded)
    }

    // ------------------------------------------------------------------
    // Interceptor integration via MockWebServer (T-F009/T-F012 parity)
    // ------------------------------------------------------------------

    @Test
    fun smallBodyFullyCapturedAndForwarded() {
        server.enqueue(MockResponse().setBody("hello response").addHeader("Content-Type", "text/plain"))
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/r1")).get().build(),
        ).execute()
        val bodyText = response.body!!.string()

        assertEquals("hello response", bodyText)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertEquals("hello response", tx!!.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
        assertEquals(14L, tx.responsePayloadSize)
        assertEquals(200, tx.responseCode)
    }

    @Test
    fun captureStopsAtLimitButCallerGetsAllBytes() {
        server.enqueue(MockResponse().setBody("abcdefghij").addHeader("Content-Type", "text/plain"))
        val interceptor = ChuckestInterceptor.Builder(context).maxContentLength(4L).build()
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/r2")).get().build(),
        ).execute()
        val bodyText = response.body!!.string()

        assertEquals("abcdefghij", bodyText)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertTrue(tx.responseBody!!.startsWith("abcd"))
        assertTrue(tx.responseBody!!.endsWith(RequestCapture.TRUNCATION_MARKER))
        assertEquals(10L, tx.responsePayloadSize)
    }

    @Test
    fun zeroBudgetRecordsMetadataOnlyAndNoBody() {
        server.enqueue(MockResponse().setBody("abcdefghij").addHeader("Content-Type", "text/plain"))
        val interceptor = ChuckestInterceptor.Builder(context).maxContentLength(0L).build()
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/r3")).get().build(),
        ).execute()
        assertEquals("abcdefghij", response.body!!.string())

        // No capture: terminal event dispatched immediately, body stays absent.
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals(200, tx.responseCode)
        assertNull(tx.responseBody)
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
    }

    @Test
    fun delayedResponseWorks() {
        server.enqueue(
            MockResponse().setBody("delayed-body").setBodyDelay(300, TimeUnit.MILLISECONDS)
                .addHeader("Content-Type", "text/plain"),
        )
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val start = System.nanoTime()
        val response = client.newCall(
            Request.Builder().url(url("/delayed")).get().build(),
        ).execute()
        val bodyText = response.body!!.string()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertEquals("delayed-body", bodyText)
        assertTrue("body was actually delayed (${elapsedMs}ms)", elapsedMs >= 200)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("delayed-body", tx.responseBody)
        assertEquals(12L, tx.responsePayloadSize)
    }

    @Test
    fun largeBinaryBodyBoundedByDefaultBudget() {
        val random = Random(42)
        val data = ByteArray(600_000) { (random.nextInt(-128, 128)).toByte() }
        server.enqueue(
            MockResponse().setBody(Buffer().write(data)).addHeader("Content-Type", "application/octet-stream"),
        )
        val interceptor = ChuckestInterceptor(context) // default 250 000 budget
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/big")).get().build(),
        ).execute()
        val callerBytes = response.body!!.bytes()

        // Caller receives the complete 600KB body (F024: budget stops the
        // capture, not the host network).
        assertArrayEquals(data, callerBytes)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertTrue("binary body must be flagged encoded", tx.isResponseBodyEncoded)
        assertEquals(RequestCapture.TRUNCATION_MARKER, tx.responseBody)
        assertEquals(600_000L, tx.responsePayloadSize)
    }

    @Test
    fun callerBytesMatchUninstrumentedClient() {
        val random = Random(123)
        val data = ByteArray(20_000) { (random.nextInt(-128, 128)).toByte() }
        val buf1 = Buffer().write(data)
        val buf2 = Buffer().write(data)
        server.enqueue(MockResponse().setBody(buf1).addHeader("Content-Type", "application/octet-stream"))
        server.enqueue(MockResponse().setBody(buf2).addHeader("Content-Type", "application/octet-stream"))

        val baseline = OkHttpClient()
        val instrumented = OkHttpClient.Builder().addInterceptor(ChuckestInterceptor(context)).build()

        val a = baseline.newCall(Request.Builder().url(url("/a")).get().build()).execute()
        val aBytes = a.body!!.bytes()
        a.close()

        val b = instrumented.newCall(Request.Builder().url(url("/b")).get().build()).execute()
        val bBytes = b.body!!.bytes()
        assertEquals(data.size.toLong(), b.body!!.contentLength())
        b.close()

        assertArrayEquals(aBytes, bBytes)
        assertArrayEquals(data, bBytes)
    }

    @Test
    fun headRequestGetsNoBodyAndImmediateFinalEvent() {
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Length", "100"))

        val response = client.newCall(
            Request.Builder().url(url("/head")).head().build(),
        ).execute()
        assertEquals(200, response.code)
        response.close()

        // HEAD: no capture, no deferred finalization — terminal event fired
        // synchronously inside intercept (2 events: request + response).
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertNull(tx.responseBody)
        assertNull(tx.responsePayloadSize)
    }
}
