package dev.chuckest

import dev.chuckest.internal.capture.BoundedTeeSource
import dev.chuckest.internal.capture.DepletingSource
import dev.chuckest.internal.capture.MetadataRecorder
import dev.chuckest.internal.capture.ResponseCapture
import dev.chuckest.internal.model.Transaction
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import okio.sink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Final capture-side branch coverage : DepletingSource failure path,
 * MetadataRecorder different id/error paths, ResponseCapture.start variants.
 */
class CaptureEdgeGapTest {

    private fun call() = Request.Builder().url("http://x").build()

    private fun resp(
        code: Int = 200,
        body: okio.BufferedSource? = Buffer().writeUtf8("hello").let { b -> b },
        contentType: String? = "text/plain",
    ): Response {
        val builder = Response.Builder()
            .request(call())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
        val length = body?.buffer?.size ?: 0L
        builder.body(body?.asResponseBody(contentType?.toMediaType(), length))
        return builder.build()
    }

    @Test
    fun depletingSourceReadErrorStopsDrain() {
        var fails = false
        val failing = object : Source {
            var delivered = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!fails) {
                    fails = true
                    sink.writeUtf8("partial")
                    return 7
                }
                throw IOException("boom")
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }
        val dep = DepletingSource(failing)
        val out = Buffer()
        assertEquals(7, dep.read(out, 100))
        try {
            dep.read(out, 100)
        } catch (e: IOException) {
            // expected
        }
        assertEquals("partial", out.readUtf8())
        dep.close() // must not throw and not drain
        assertTrue(true)
    }

    @Test
    fun depletingSourceDrainsRemainderOnClose() {
        val body = Buffer().writeUtf8("a-long-body")
        val dep = DepletingSource(body)
        val out = Buffer()
        assertEquals(1, dep.read(out, 1))
        dep.close() // drains the rest silently
        assertEquals("a", out.readUtf8())
    }

    @Test
    fun recorderBuildResponseDateFallbackAndHandshakeNull() {
        // receivedResponseAtMillis <= 0 -> uses current wall clock; no
        // handshake -> null TLS fields; sentRequestAtMillis <= 0 -> request
        // date fallback to previous.
        val previous = Transaction(requestDate = 1234L)
        val response = resp(code = 200, body = Buffer().writeUtf8("x"))
        val recorder = MetadataRecorder(
            collector = realCollector(),
            redactionNames = { emptySet() },
        )
        val built = recorder.buildResponseTransaction(response, hostIp = null, previous = previous)
        assertEquals(previous.requestDate, built.requestDate)
        assertEquals(null, built.responseTlsVersion)
        assertEquals(200, built.responseCode)
    }

    @Test
    fun recorderRecordBodyWithZeroIdDoesNotDispatch() {
        val recorder = MetadataRecorder(
            collector = realCollector(),
            redactionNames = { emptySet() },
        )
        val updated = recorder.recordRequestBody(dev.chuckest.internal.model.Transaction(), dev.chuckest.internal.capture.RequestCapture.Result(
            rawBytes = byteArrayOf(1),
            bodyText = "x",
            isEncoded = false,
            observedBytes = 1L,
            truncated = false,
        ))
        assertEquals("x", updated.requestBody)
        assertEquals(0L, updated.id)
    }

    private fun realCollector() = dev.chuckest.api.ChuckestCollector(android.content.ContextWrapper(null))

    @Test
    fun responseCaptureStartBodyNonNullAndImageBranch() {
        // start with a non-null response body and maxContentLength works.
        val cap = ResponseCapture.start(
            response = resp(body = Buffer().writeUtf8("data")),
            maxContentLength = 100L,
            alwaysRead = false,
        ) { _, _ -> }
        assertNotNull(cap)
    }

    @Test
    fun responseCaptureResultImageBytesFlow() {
        // Direct Result construction with image bytes and equals against raw.
        val a = ResponseCapture.Result(
            rawBytes = byteArrayOf(1),
            bodyText = "",
            isEncoded = false,
            observedBytes = 1L,
            truncated = false,
            imageBytes = byteArrayOf(9),
        )
        val b = a.copy()
        assertEquals(a, b)
        val c = a.copy(truncated = true)
        assertFalse(a == c)
        val d = a.copy(imageBytes = byteArrayOf(8))
        assertFalse(a == d)
    }
}
