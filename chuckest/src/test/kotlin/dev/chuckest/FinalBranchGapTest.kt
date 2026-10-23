package dev.chuckest

import dev.chuckest.api.BodyDecoder
import dev.chuckest.api.ContentEncodingDecoder
import dev.chuckest.internal.decoding.ContentDecoderChain
import dev.chuckest.internal.decoding.ResolvedBody
import dev.chuckest.internal.format.BodyFormatter
import dev.chuckest.internal.export.HarExporter
import dev.chuckest.internal.export.LogExporter
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.support.FormattedUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.gzip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream

/**
 * Final targeted branch battery : JSON parser corners, XML/form safety,
 * HAR/log null shapes, FormattedUrl edges, decoder-chain failure modes.
 */
class FinalBranchGapTest {

    private fun raw(body: String) = BodyFormatter.format(body, "application/json")

    // ---- JsonPrettyParser remaining edges ----

    @Test
    fun parserExoticNumbers() {
        assertEquals("-0", raw("-0"))
        assertEquals("0", raw("0"))
        assertEquals("0.0", raw("0.0"))
        assertEquals("9e99", raw("9e99"))
        assertEquals("-0.5E-2", raw("-0.5E-2"))
        assertEquals("-01", raw("-01"))
        assertEquals("1.2.3", raw("1.2.3"))
        assertEquals("1e1e1", raw("1e1e1"))
        assertEquals("1e-", raw("1e-"))
        assertEquals("1e+1", raw("1e+1"))
        assertEquals("1e1", raw("1e1"))
    }

    @Test
    fun parserTrailingAndNestedEdges() {
        // Malformed trailing data falls back raw.
        assertEquals("{\"a\":1},", raw("{\"a\":1},"))
        assertEquals("[1]x", raw("[1]x"))
        assertEquals("{\"a\":1}{\"b\":2}", raw("{\"a\":1}{\"b\":2}"))
        // Valid nested/empty-key inputs format.
        val nested = raw("{\"a\":{\"b\":2}}")
        assertTrue("nested: $nested", nested.contains("\"a\": {"))
        val arr = raw("[[1],[2]]")
        assertTrue("arr: $arr", arr.contains("1\n  ]"))
        val emptyKey = raw("{\"\":1}")
        assertTrue("emptyKey: $emptyKey", emptyKey.contains("\"\": 1"))
        val unicode = raw("{\"a\":\"\\uD800\"}")
        assertTrue("unicode: $unicode", unicode.contains("\"a\": \"\\uD800\""))
    }

    // ---- XML + form ----

    @Test
    fun xmlEdges() {
        assertTrue(BodyFormatter.formatXml("<a/>").contains("<a/>"))
        assertEquals("", BodyFormatter.formatXml(""))
        assertEquals("   ", BodyFormatter.formatXml("   "))
        // Malformed XML -> raw verbatim.
        val bad = "<a><b></a>"
        assertEquals(bad, BodyFormatter.formatXml(bad))
        // DOCTYPE entity must not expand and malformed DTD falls back raw.
        val dtd = "<!DOCTYPE a [<!ENTITY x \"y\">]><a>&x;</a>"
        val out = BodyFormatter.formatXml(dtd)
        assertTrue(out.length >= dtd.length)
    }

    @Test
    fun formEdges() {
        assertEquals("a: 1\nb: two words", BodyFormatter.formatUrlEncodedForm("a=1&b=two+words"))
        assertEquals("a: 1\nb: x=y", BodyFormatter.formatUrlEncodedForm("a=1&b=x=y"))
        assertEquals("a: ", BodyFormatter.formatUrlEncodedForm("a="))
        assertEquals("a: ", BodyFormatter.formatUrlEncodedForm("a"))
        assertEquals("a: 1\na: 2", BodyFormatter.formatUrlEncodedForm("a=1&a=2"))
        assertEquals("a=%zz", BodyFormatter.formatUrlEncodedForm("a=%zz"))
        assertEquals("a=%", BodyFormatter.formatUrlEncodedForm("a=%"))
        assertEquals("", BodyFormatter.formatUrlEncodedForm(""))
        assertEquals("   ", BodyFormatter.formatUrlEncodedForm("   "))
        assertEquals("a: b c", BodyFormatter.formatUrlEncodedForm("a=b%20c"))
    }

    // ---- HAR null shapes ----

    @Test
    fun harNullProtocolAndContentType() {
        val t = Transaction(
            method = "GET",
            url = "http://localhost/x",
            requestContentType = null,
            requestHeadersSize = null,
            requestPayloadSize = 4L,
            requestBody = "data",
            responseCode = 200,
            responseHeadersSize = null,
            responsePayloadSize = null,
            responseContentType = null,
            protocol = null,
            tookMs = 10L,
            requestDate = 1L,
        )
        val json = HarExporter.harJson(listOf(t), "C", "1")
        assertTrue(json.contains("\"httpVersion\":\"\""))
        assertTrue(json.contains("\"headersSize\":0"))
        assertTrue(json.contains("\"postData\":{\"mimeType\":\"application/octet-stream\",\"text\":\"data\"}"))
        assertTrue(json.contains("\"mimeType\":\"text/plain\""))
    }

    @Test
    fun harServerIpAndGracefulEmptyDate() {
        val t = Transaction(requestDate = null, hostIp = "9.9.9.9", responseCode = 404, responseMessage = null)
        val json = HarExporter.harJson(listOf(t), "C", "1")
        assertFalse(json.contains("startedDateTime"))
        assertTrue(json.contains("\"serverIPAddress\":\"9.9.9.9\""))
        assertTrue(json.contains("\"statusText\":\"\""))
    }

    // ---- Log null/markdown combos ----

    @Test
    fun logStatusCodeAndHeaderRaw() {
        val t = Transaction(
            method = "GET",
            url = "http://localhost/x",
            responseCode = 500,
            responseMessage = "Boom",
            responseHeaders = listOf("X" to "y"),
            responseBody = "err",
            responsePayloadSize = 3L,
            requestHeaders = null,
            requestBody = null,
            error = null,
        )
        val log = LogExporter.formatSingle(t)
        assertTrue(log.contains("Status: 500 Boom"))
        assertTrue(log.contains("X: y"))
        assertTrue(log.contains("err"))
        assertTrue(log.contains("Body is empty"))
    }

    // ---- FormattedUrl edges ----

    @Test
    fun formattedUrlNullAndPortBranches() {
        assertEquals(null, FormattedUrl.from(null, true))
        assertEquals(null, FormattedUrl.from("", false))
        assertEquals("http://h:1/x", FormattedUrl.from("http://h:1/x", false)!!.url)
        assertEquals("http://h/x", FormattedUrl.from("http://h:80/x", false)!!.url)
        assertEquals("https://h/x", FormattedUrl.from("https://h:443/x", true)!!.url)
        assertFalse(FormattedUrl.doesUrlRequireEncoding("http://h/x"))
        assertEquals("", FormattedUrl.from("http://h", false)!!.pathWithQuery)
        assertEquals("http://h", FormattedUrl.from("http://h", false)!!.url)
    }

    // ---- Decoder chain failure modes ----

    private val gzipBytes: ByteArray by lazy {
        val bos = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(bos).use { it.write("hello world".toByteArray()) }
        bos.toByteArray()
    }

    @Test
    fun chainIdentityEmptyAndUnknown() {
        val empty = ContentDecoderChain.resolveContentEncoding(ByteArray(0), "gzip", emptyList(), 1000)
        assertTrue(empty.supported)

        val identity = ContentDecoderChain.resolveContentEncoding(gzipBytes, "identity", emptyList(), 1000)
        assertTrue(identity.supported)

        val unknown = ContentDecoderChain.resolveContentEncoding(gzipBytes, "br", emptyList(), 1000)
        assertFalse(unknown.supported); assertFalse(unknown.failed)

        val composite = ContentDecoderChain.resolveContentEncoding(gzipBytes, "gzip, br", emptyList(), 1000)
        assertFalse(composite.supported)
    }

    @Test
    fun chainCustomDecoderFallthroughAndContainment() {
        var invoked = false
        val decoder = object : ContentEncodingDecoder {
            override val encoding: String = "magic"
            override fun decode(source: InputStream): InputStream {
                invoked = true
                return source
            }
            override fun toString(): String = "magic"
        }
        val ok = ContentDecoderChain.resolveContentEncoding(gzipBytes, "magic", listOf(decoder), 1000)
        assertTrue(invoked)
        assertTrue(ok.supported)
        assertFalse(ok.truncated)

        val thrower = object : ContentEncodingDecoder {
            override val encoding: String = "boom"
            override fun decode(source: InputStream): InputStream {
                throw IOException("nope")
            }
        }
        val failed = ContentDecoderChain.resolveContentEncoding(gzipBytes, "boom", listOf(thrower), 1000)
        assertFalse(failed.supported)
        assertTrue(failed.failed)

        val runtimeThrower = object : ContentEncodingDecoder {
            override val encoding: String = "runtimeboom"
            override fun decode(source: InputStream): InputStream = throw IllegalStateException("x")
        }
        val contained = ContentDecoderChain.resolveContentEncoding(gzipBytes, "runtimeboom", listOf(runtimeThrower), 1000)
        assertFalse(contained.supported)
        assertTrue(contained.failed)
    }

    @Test
    fun chainCustomBodyDecoderNullFallthroughAndContainment() {
        val nullDecoder = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: okio.ByteString): String? = null
            override fun decodeResponse(response: Response, body: okio.ByteString): String? = null
        }
        val req = Request.Builder().url("http://x").build()
        val body = Buffer().writeUtf8("plain")
        val resp = Response.Builder()
            .request(req)
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.asResponseBody("text/plain".toMediaType(), 5))
            .build()
        val (text, encoded) = ContentDecoderChain.displayText(
            resolved = ResolvedBody("plain".toByteArray(), supported = true, truncated = false, failed = false),
            isRequest = true,
            request = req,
            response = resp,
            bodyDecoders = listOf(nullDecoder),
        )
        assertFalse(encoded)
        assertTrue(text.isNotEmpty())
    }
}
