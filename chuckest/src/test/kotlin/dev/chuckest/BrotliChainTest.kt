package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.brotli.BrotliDecoder
import dev.chuckest.internal.capture.RequestCapture
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/**
 * (F015) end-to-end tests for the FULL profile: the real
 * [BrotliDecoder] (test-only dependency on `:chuckest-brotli`) wired through
 * the public [ChuckestInterceptor.Builder.addContentEncodingDecoder].
 *
 * These tests prove the explicit-registration contract:
 * - with `BrotliDecoder` registered, `br` payloads are decoded for display
 * while the caller keeps the raw wire bytes;
 * - with the class merely present on the classpath (no registration), the
 * same payload remains undecoded and explicitly flagged;
 * - malformed/truncated `br` payloads never turn into caller failures.
 *
 * The CORE-only honest `br`-unsupported case without the plugin on the
 * classpath is covered by [ContentDecodingTest.coreWithoutBrotliRegistrationLeavesBrUnsupportedAndUntouched].
 */
class BrotliChainTest {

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

    /** 100-line UTF-8 JSON payload, 3400 decoded bytes, 52-byte brotli stream (quality=4). */
    private val brPayload: ByteArray = Base64.getDecoder().decode(
        "G0cNAETd1l/isiG99SeDIBMEEcQSrIZussQ/TgwLwAkABkqGsjZLoHVC4TeWf39xYmNKAQ==",
    )

    private val decodedPayload: String = "{\"ok\":true,\"text\":\"Привіт\"}\n".repeat(100)

    private fun enqueueBr(payload: ByteArray, contentType: String = "application/json") {
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(payload))
                .addHeader("Content-Type", contentType)
                .addHeader("Content-Encoding", "br"),
        )
    }

    private fun execute(interceptor: ChuckestInterceptor, path: String = "/br"): ByteArray {
        val response = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
            .newCall(Request.Builder().url(url(path)).build())
            .execute()
        return response.use { it.body!!.bytes() }
    }

    @Test
    fun registeredBrotliDecodesBrResponse() {
        enqueueBr(brPayload)
        val interceptor = ChuckestInterceptor.Builder(context)
            .addContentEncodingDecoder(BrotliDecoder())
            .build()

        val callerBytes = execute(interceptor)

        // Caller sees the raw wire bytes; display text is the decoded body.
        assertArrayEquals(brPayload, callerBytes)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals(decodedPayload, tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
        assertEquals(brPayload.size.toLong(), tx.responsePayloadSize)
    }

    @Test
    fun classOnClasspathButNotRegisteredLeavesBrUndecoded() {
        // The plugin classes are on this test classpath, but without explicit
        // registration the core must keep the honest undecoded state.
        enqueueBr(brPayload)
        val interceptor = ChuckestInterceptor(context)

        val callerBytes = execute(interceptor)

        assertArrayEquals(brPayload, callerBytes)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
        assertEquals(brPayload.size.toLong(), tx.responsePayloadSize)
    }

    @Test
    fun malformedBrWithRegisteredDecoderDoesNotBreakCaller() {
        // `Content-Encoding: br` but the body is not a valid brotli stream:
        // the decoder fails, the capture records the unsupported state and
        // the caller still receives the original wire bytes.
        val wire = "plain text, definitely not brotli".toByteArray()
        enqueueBr(wire)
        val interceptor = ChuckestInterceptor.Builder(context)
            .addContentEncodingDecoder(BrotliDecoder())
            .build()

        val callerBytes = execute(interceptor)

        assertArrayEquals(wire, callerBytes)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
        assertEquals(wire.size.toLong(), tx.responsePayloadSize)
    }

    @Test
    fun truncatedBrWithRegisteredDecoderDoesNotBreakCaller() {
        val wire = brPayload.copyOf(2)
        enqueueBr(wire)
        val interceptor = ChuckestInterceptor.Builder(context)
            .addContentEncodingDecoder(BrotliDecoder())
            .build()

        val callerBytes = execute(interceptor)

        assertArrayEquals(wire, callerBytes)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
    }

    @Test
    fun brotliExpansionIsBoundedByCaptureBudget() {
        // 14-byte wire stream expands to 100_000 characters. With a 64 KiB
        // budget the decoded display text is capped, the raw preview keeps
        // the whole 14-byte wire, and the expansion never allocates the
        // full 100 KB into the decoded output (F024).
        val bigWire = Base64.getDecoder().decode("W5+GAUAqTCwuCwPLL0A=")
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(bigWire))
                .addHeader("Content-Type", "text/plain")
                .addHeader("Content-Encoding", "br"),
        )
        val budget = 64_000L
        val interceptor = ChuckestInterceptor.Builder(context)
            .maxContentLength(budget)
            .addContentEncodingDecoder(BrotliDecoder())
            .build()

        val callerBytes = execute(interceptor)

        assertArrayEquals(bigWire, callerBytes)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals(budget.toInt(), tx.responseBody!!.length - RequestCapture.TRUNCATION_MARKER.length)
        assertTrue(tx.responseBody!!.endsWith(RequestCapture.TRUNCATION_MARKER))
        assertFalse(tx.isResponseBodyEncoded)
        assertEquals(bigWire.size.toLong(), tx.responsePayloadSize)
    }

    @Test
    fun registeredBrotliDecodesBrRequestBody() {
        server.enqueue(MockResponse().setBody("ok"))
        val interceptor = ChuckestInterceptor.Builder(context)
            .addContentEncodingDecoder(BrotliDecoder())
            .build()
        val request = Request.Builder().url(url("/post"))
            .header("Content-Encoding", "br")
            .post(brPayload.toRequestBody("application/json".toMediaType()))
            .build()

        val response = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
            .newCall(request)
            .execute()

        response.use { assertEquals("ok", it.body!!.string()) }
        // Server received the compressed wire bytes unchanged.
        assertArrayEquals(brPayload, server.takeRequest().body.readByteArray())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals(decodedPayload, tx.requestBody)
        assertFalse(tx.isRequestBodyEncoded)
    }

    @Test
    fun requestAndResponseBrAreDecodedIndependently() {
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(brPayload))
                .addHeader("Content-Type", "application/json")
                .addHeader("Content-Encoding", "br"),
        )
        val interceptor = ChuckestInterceptor.Builder(context)
            .addContentEncodingDecoder(BrotliDecoder())
            .build()
        val request = Request.Builder().url(url("/both"))
            .header("Content-Encoding", "br")
            .post(brPayload.toRequestBody("application/json".toMediaType()))
            .build()

        val response = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
            .newCall(request)
            .execute()

        response.use { assertEquals(brPayload.size.toLong(), it.body!!.bytes().size.toLong()) }
        assertArrayEquals(brPayload, server.takeRequest().body.readByteArray())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals(decodedPayload, tx.requestBody)
        assertEquals(decodedPayload, tx.responseBody)
        assertFalse(tx.isRequestBodyEncoded)
        assertFalse(tx.isResponseBodyEncoded)
    }
}
