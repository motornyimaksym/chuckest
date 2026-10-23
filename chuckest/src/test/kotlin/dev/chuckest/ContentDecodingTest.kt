package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.BodyDecoder
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.ContentEncodingDecoder
import dev.chuckest.internal.capture.RequestCapture
import dev.chuckest.internal.decoding.PlainTextDecoder
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/** content-encoding, charset/plaintext and custom display decoder contracts. */
class ContentDecodingTest {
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

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { output ->
        GZIPOutputStream(output).use { gzip -> gzip.write(bytes) }
        output.toByteArray()
    }

    private fun enqueue(bytes: ByteArray, contentEncoding: String? = null, contentType: String = "text/plain") {
        val response = MockResponse().setBody(Buffer().write(bytes)).addHeader("Content-Type", contentType)
        if (contentEncoding != null) response.addHeader("Content-Encoding", contentEncoding)
        server.enqueue(response)
    }

    private fun execute(
        interceptor: ChuckestInterceptor,
        path: String = "/decode",
        acceptEncoding: String? = null,
    ): ByteArray {
        val request = Request.Builder().url(url(path)).get().apply {
            if (acceptEncoding != null) header("Accept-Encoding", acceptEncoding)
        }.build()
        return OkHttpClient.Builder().addInterceptor(interceptor).build().newCall(request).execute().use {
            it.body!!.bytes()
        }
    }

    private fun gzipResponseDecoder(decoder: ContentEncodingDecoder) =
        ChuckestInterceptor.Builder(context).addContentEncodingDecoder(decoder).build()

    @Test
    fun gzipResponseAtApplicationPositionKeepsWireBytesAndRecordsDecodedText() {
        val wire = gzip("plain-gzip-body".toByteArray())
        enqueue(wire, "gzip")
        val interceptor = ChuckestInterceptor(context)

        assertArrayEquals(wire, execute(interceptor, acceptEncoding = "identity"))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("plain-gzip-body", tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
        assertEquals(wire.size.toLong(), tx.responsePayloadSize)
    }

    @Test
    fun gzipResponseAtNetworkPositionHasSameDecodedDisplay() {
        val wire = gzip("plain-gzip-body".toByteArray())
        enqueue(wire, "gzip")
        val interceptor = ChuckestInterceptor(context)
        val request = Request.Builder().url(url("/network-gzip")).header("Accept-Encoding", "identity").build()
        val callerBytes = OkHttpClient.Builder().addNetworkInterceptor(interceptor).build()
            .newCall(request).execute().use { it.body!!.bytes() }

        assertArrayEquals(wire, callerBytes)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("plain-gzip-body", tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
        assertEquals(wire.size.toLong(), tx.responsePayloadSize)
    }

    @Test
    fun gzipRequestIsDecodedForDisplayButServerReceivesOriginalBytes() {
        val plain = "request-gzip-body".toByteArray()
        val wire = gzip(plain)
        server.enqueue(MockResponse().setBody("ok"))
        val interceptor = ChuckestInterceptor(context)
        val request = Request.Builder().url(url("/gzip-request"))
            .header("Content-Encoding", "gzip")
            .post(wire.toRequestBody("text/plain".toMediaType()))
            .build()
        val response = OkHttpClient.Builder().addInterceptor(interceptor).build().newCall(request).execute()
        assertEquals("ok", response.body!!.string())
        val received = server.takeRequest().body.readByteArray()

        assertArrayEquals(wire, received)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("request-gzip-body", tx.requestBody)
        assertFalse(tx.isRequestBodyEncoded)
    }

    @Test
    fun explicitIdentityEncodingPassesTextThrough() {
        enqueue("identity-text".toByteArray(), "identity")
        val interceptor = ChuckestInterceptor(context)
        execute(interceptor)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("identity-text", tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
    }

    @Test
    fun responseWithoutContentEncodingRemainsPlainText() {
        enqueue("already-decoded".toByteArray())
        val interceptor = ChuckestInterceptor(context)
        assertArrayEquals("already-decoded".toByteArray(), execute(interceptor))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("already-decoded", tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
    }

    @Test
    fun malformedGzipFlagsEncodedAndPreservesCallerBytes() {
        val wire = "not-a-gzip".toByteArray()
        enqueue(wire, "gzip")
        val interceptor = ChuckestInterceptor(context)
        assertArrayEquals(wire, execute(interceptor, acceptEncoding = "identity"))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
    }

    @Test
    fun gzipExpansionIsCappedAtCaptureBudget() {
        val wire = gzip(ByteArray(3 * 1024 * 1024))
        enqueue(wire, "gzip")
        val interceptor = ChuckestInterceptor.Builder(context).maxContentLength(64_000).build()
        assertArrayEquals(wire, execute(interceptor, acceptEncoding = "identity"))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertTrue(tx.isResponseBodyEncoded)
        assertTrue((tx.responseBody?.length ?: 0) <= 64_000 + RequestCapture.TRUNCATION_MARKER.length)
        assertEquals(wire.size.toLong(), tx.responsePayloadSize)
        assertTrue(wire.size < 64_000)
    }

    @Test
    fun composedContentEncodingIsUnsupported() {
        val wire = gzip("not decomposed".toByteArray())
        enqueue(wire, "gzip, br")
        val interceptor = ChuckestInterceptor(context)
        assertArrayEquals(wire, execute(interceptor, acceptEncoding = "identity"))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
    }

    @Test
    fun unknownDeflateEncodingIsUnsupported() {
        enqueue("deflate-wire".toByteArray(), "deflate")
        val interceptor = ChuckestInterceptor(context)
        execute(interceptor, acceptEncoding = "identity")
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
    }

    @Test
    fun coreWithoutBrotliRegistrationLeavesBrUnsupportedAndUntouched() {
        val wire = byteArrayOf(0x42, 0x52, 0x01, 0x02)
        enqueue(wire, "br", "application/octet-stream")
        val interceptor = ChuckestInterceptor(context)
        assertArrayEquals(wire, execute(interceptor, acceptEncoding = "identity"))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
    }

    @Test
    fun registeredContentEncodingDecoderProducesText() {
        val decoder = object : ContentEncodingDecoder {
            override val encoding = "br"
            override fun decode(capturedInput: java.io.InputStream) =
                ByteArrayInputStream(capturedInput.readBytes().copyOfRange("prefix:".length, "prefix:decoded-br".length))
        }
        enqueue("prefix:decoded-br".toByteArray(), "br")
        val interceptor = gzipResponseDecoder(decoder)
        execute(interceptor, acceptEncoding = "identity")
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("decoded-br", tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
    }

    @Test
    fun contentEncodingDecoderIOExceptionFallsBackToUnsupported() {
        val decoder = object : ContentEncodingDecoder {
            override val encoding = "br"
            override fun decode(capturedInput: java.io.InputStream): java.io.InputStream =
                throw IOException("synthetic decoder failure")
        }
        val wire = "encoded".toByteArray()
        enqueue(wire, "br")
        val interceptor = gzipResponseDecoder(decoder)
        assertArrayEquals(wire, execute(interceptor, acceptEncoding = "identity"))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("", tx.responseBody)
        assertTrue(tx.isResponseBodyEncoded)
    }

    @Test
    fun customContentDecoderOutputIsBoundedAndMarkedTruncated() {
        val decoder = object : ContentEncodingDecoder {
            override val encoding = "br"
            override fun decode(capturedInput: java.io.InputStream) = ByteArrayInputStream("0123456789abcdefghij".toByteArray())
        }
        val wire = "small".toByteArray()
        enqueue(wire, "br")
        val interceptor = ChuckestInterceptor.Builder(context)
            .maxContentLength(8)
            .addContentEncodingDecoder(decoder)
            .build()
        assertArrayEquals(wire, execute(interceptor, acceptEncoding = "identity"))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("01234567" + RequestCapture.TRUNCATION_MARKER, tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
        assertEquals(wire.size.toLong(), tx.responsePayloadSize)
    }

    @Test
    fun firstMatchingContentEncodingDecoderWins() {
        val secondCalled = AtomicBoolean(false)
        val first = object : ContentEncodingDecoder {
            override val encoding = "br"
            override fun decode(capturedInput: java.io.InputStream) = ByteArrayInputStream("first".toByteArray())
        }
        val second = object : ContentEncodingDecoder {
            override val encoding = "BR"
            override fun decode(capturedInput: java.io.InputStream): java.io.InputStream {
                secondCalled.set(true)
                return ByteArrayInputStream("second".toByteArray())
            }
        }
        enqueue("wire".toByteArray(), "br")
        val interceptor = ChuckestInterceptor.Builder(context)
            .addContentEncodingDecoder(first)
            .addContentEncodingDecoder(second)
            .build()
        execute(interceptor, acceptEncoding = "identity")
        assertEquals("first", interceptor.metadataRecorder.lastBuiltTransaction!!.responseBody)
        assertFalse(secondCalled.get())
    }

    @Test
    fun utf8BomIsStripped() {
        val bytes = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "hello".toByteArray()
        assertEquals("hello" to false, PlainTextDecoder.decode(bytes, "text/plain"))
    }

    @Test
    fun utf16LeBomIsStripped() {
        val bytes = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + "hi".toByteArray(StandardCharsets.UTF_16LE)
        assertEquals("hi" to false, PlainTextDecoder.decode(bytes, "text/plain"))
    }

    @Test
    fun utf16BeBomIsStripped() {
        val bytes = byteArrayOf(0xfe.toByte(), 0xff.toByte()) + "hi".toByteArray(StandardCharsets.UTF_16BE)
        assertEquals("hi" to false, PlainTextDecoder.decode(bytes, "text/plain"))
    }

    @Test
    fun standaloneUtf16LeBomIsNotTreatedAsText() {
        assertEquals("" to true, PlainTextDecoder.decode(byteArrayOf(0xff.toByte(), 0xfe.toByte()), "text/plain"))
    }

    @Test
    fun declaredLatin1CharsetDecodesCafé() {
        val bytes = "café".toByteArray(Charset.forName("ISO-8859-1"))
        assertEquals("café" to false, PlainTextDecoder.decode(bytes, "text/plain; charset=iso-8859-1"))
    }

    @Test
    fun invalidCharsetFallsBackToUtf8Strictly() {
        assertEquals("valid UTF-8" to false, PlainTextDecoder.decode("valid UTF-8".toByteArray(), "text/plain; charset=not-a-charset"))
        assertEquals("" to true, PlainTextDecoder.decode(byteArrayOf(0xff.toByte()), "text/plain; charset=not-a-charset"))
    }

    @Test
    fun nulByteMakesEvenDeclaredPlainTextBinary() {
        assertEquals("" to true, PlainTextDecoder.decode(byteArrayOf(0x41, 0x00, 0x42), "text/plain; charset=utf-8"))
    }

    @Test
    fun truncatedMultibyteUtf8IsEncoded() {
        val complete = "прив".toByteArray(StandardCharsets.UTF_8)
        assertEquals("" to true, PlainTextDecoder.decode(complete.copyOf(complete.size - 1), "text/plain; charset=utf-8"))
    }

    @Test
    fun emptyBodyIsNotEncoded() {
        assertEquals("" to false, PlainTextDecoder.decode(byteArrayOf(), "text/plain"))
    }

    @Test
    fun disallowedControlBytesMakeBodyBinary() {
        assertEquals("" to true, PlainTextDecoder.decode(byteArrayOf(0x01, 0x0b, 0x0c, 0x1f), "text/plain"))
    }

    @Test
    fun responseUsesDeclaredCharsetEndToEnd() {
        enqueue("café".toByteArray(Charset.forName("ISO-8859-1")), contentType = "text/plain; charset=iso-8859-1")
        val interceptor = ChuckestInterceptor(context)
        execute(interceptor)
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("café", tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
    }

    @Test
    fun bodyDecoderNullFallsThroughInRegistrationOrder() {
        val calls = mutableListOf<String>()
        val first = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? { calls += "first-request"; return null }
            override fun decodeResponse(response: okhttp3.Response, body: ByteString): String? { calls += "first-response"; return null }
        }
        val second = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? = null
            override fun decodeResponse(response: okhttp3.Response, body: ByteString): String? { calls += "second-response"; return "second" }
        }
        enqueue("plain".toByteArray())
        val interceptor = ChuckestInterceptor.Builder(context).addBodyDecoder(first).addBodyDecoder(second).build()
        execute(interceptor)
        assertEquals("second", interceptor.metadataRecorder.lastBuiltTransaction!!.responseBody)
        assertFalse(interceptor.metadataRecorder.lastBuiltTransaction!!.isResponseBodyEncoded)
        assertEquals(listOf("first-response", "second-response"), calls)
    }

    @Test
    fun firstNonNullBodyDecoderStopsTheChain() {
        val secondCalled = AtomicBoolean(false)
        val first = responseDecoder { _, _ -> "first" }
        val second = responseDecoder { _, _ -> secondCalled.set(true); "second" }
        enqueue("plain".toByteArray())
        val interceptor = ChuckestInterceptor.Builder(context).addBodyDecoder(first).addBodyDecoder(second).build()
        execute(interceptor)
        assertEquals("first", interceptor.metadataRecorder.lastBuiltTransaction!!.responseBody)
        assertFalse(secondCalled.get())
    }

    @Test
    fun bodyDecoderIOExceptionFallsThroughToNextDecoder() {
        val first = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? = null
            override fun decodeResponse(response: okhttp3.Response, body: ByteString): String? = throw IOException("not mine")
        }
        val second = responseDecoder { _, _ -> "after-io" }
        enqueue("plain".toByteArray())
        val interceptor = ChuckestInterceptor.Builder(context).addBodyDecoder(first).addBodyDecoder(second).build()
        execute(interceptor)
        assertEquals("after-io", interceptor.metadataRecorder.lastBuiltTransaction!!.responseBody)
    }

    @Test
    fun runtimeBodyDecoderFailureIsContainedAndCallerStillReadsBody() {
        val throwing = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? = throw IllegalStateException("synthetic")
            override fun decodeResponse(response: okhttp3.Response, body: ByteString): String? = throw IllegalStateException("synthetic")
        }
        enqueue("fallback text".toByteArray())
        val interceptor = ChuckestInterceptor.Builder(context).addBodyDecoder(throwing).build()
        assertArrayEquals("fallback text".toByteArray(), execute(interceptor))
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("fallback text", tx.responseBody)
        assertFalse(tx.isResponseBodyEncoded)
    }

    @Test
    fun bodyDecoderReceivesDecompressedResponseBytes() {
        val decoder = responseDecoder { _, body ->
            if (body.utf8() == "decoded payload") "saw-decompressed" else "wrong-bytes"
        }
        enqueue(gzip("decoded payload".toByteArray()), "gzip")
        val interceptor = ChuckestInterceptor.Builder(context).addBodyDecoder(decoder).build()
        execute(interceptor, acceptEncoding = "identity")
        assertEquals("saw-decompressed", interceptor.metadataRecorder.lastBuiltTransaction!!.responseBody)
    }

    @Test
    fun bodyDecoderReceivesOnlyBoundedCapturedPreview() {
        var observedSize = -1
        val decoder = responseDecoder { _, body -> observedSize = body.size; body.utf8() }
        enqueue("0123456789".toByteArray())
        val interceptor = ChuckestInterceptor.Builder(context).maxContentLength(4)
            .addBodyDecoder(decoder).build()
        execute(interceptor)
        assertEquals(4, observedSize)
        assertEquals("0123" + RequestCapture.TRUNCATION_MARKER, interceptor.metadataRecorder.lastBuiltTransaction!!.responseBody)
    }

    @Test
    fun requestAndResponseBodyDecoderMethodsAreSelectedBySide() {
        val requestCalls = AtomicInteger()
        val responseCalls = AtomicInteger()
        val decoder = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? {
                requestCalls.incrementAndGet()
                return "request-decoded"
            }
            override fun decodeResponse(response: okhttp3.Response, body: ByteString): String? {
                responseCalls.incrementAndGet()
                return "response-decoded"
            }
        }
        server.enqueue(MockResponse().setBody("response"))
        val interceptor = ChuckestInterceptor.Builder(context).addBodyDecoder(decoder).build()
        val request = Request.Builder().url(url("/both-sides"))
            .post("request".toRequestBody("text/plain".toMediaType())).build()
        val response = OkHttpClient.Builder().addInterceptor(interceptor).build().newCall(request).execute()
        assertEquals("response", response.body!!.string())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("request-decoded", tx.requestBody)
        assertEquals("response-decoded", tx.responseBody)
        assertEquals(1, requestCalls.get())
        assertEquals(1, responseCalls.get())
    }

    private fun responseDecoder(
        decode: (okhttp3.Response, ByteString) -> String?,
    ): BodyDecoder = object : BodyDecoder {
        override fun decodeRequest(request: Request, body: ByteString): String? = null
        override fun decodeResponse(response: okhttp3.Response, body: ByteString): String? = decode(response, body)
    }
}
