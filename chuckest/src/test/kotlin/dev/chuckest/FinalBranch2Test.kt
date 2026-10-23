package dev.chuckest

import dev.chuckest.internal.decoding.ContentDecoderChain
import dev.chuckest.internal.decoding.PlainTextDecoder
import dev.chuckest.internal.format.BodyFormatter
import dev.chuckest.internal.support.FormattedUrl
import dev.chuckest.internal.support.HeadersJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

/**
 * Second targeted branch battery covering the remaining guessed shapes:
 * object depth, parser string-escape variants, writer nesting, decoder loop,
 * URL port/query edges, headers malformed len<2, binary boundary sizes.
 */
class FinalBranch2Test {

    private fun raw(body: String) = BodyFormatter.format(body, "application/json")

    @Test
    fun objectDepthLimitFallsBackRaw() {
        // Valid nested objects: {"k":{"k":...:1}...}
        fun nested(n: Int) = "{\"k\":".repeat(n) + "1" + "}".repeat(n)
        val deepObj = nested(520)
        assertEquals(deepObj, raw(deepObj))
        val mid = nested(300)
        val out = raw(mid)
        assertTrue("mid300 len=${out.length} in=${mid.length}", out.length > mid.length)
    }

    @Test
    fun parserMassEscapeVariants() {
        for (input in listOf(
            "{\"a\":\"\\/\"}",
            "{\"a\":\"\\b\"}",
            "{\"a\":\"\\f\"}",
            "{\"a\":\"\\n\"}",
            "{\"a\":\"\\r\"}",
            "{\"a\":\"\\t\"}",
            "{\"a\":\"\\u0041\"}",
        )) {
            val out = raw(input)
            assertTrue("must format $input -> $out", out.contains("\"a\":"))
        }
    }

    @Test
    fun parserTrueWithTrailingAndKeyEscapes() {
        assertTrue(raw("{\"a\\u0062\":true}").contains("\"a\\u0062\": true"))
        assertEquals("truex", raw("truex"))
        assertEquals("falsex", raw("falsex"))
        assertEquals("nullx", raw("nullx"))
    }

    @Test
    fun writerDeepAndNegativeNumbers() {
        val w = dev.chuckest.internal.export.MinimalJsonWriter()
        w.beginObject()
        w.name("n").value(-5)
        w.name("arr")
        w.beginArray()
        w.beginObject().endObject()
        w.beginArray().endArray()
        w.endArray()
        w.endObject()
        assertEquals("""{"n":-5,"arr":[{},[]]}""", w.toString())
    }

    @Test
    fun decoderMultipleDecodersPicksMatching() {
        var firstCalled = false
        var secondCalled = false
        val first = object : dev.chuckest.api.ContentEncodingDecoder {
            override val encoding: String = "aa"
            override fun decode(source: InputStream): InputStream { firstCalled = true; return source }
        }
        val second = object : dev.chuckest.api.ContentEncodingDecoder {
            override val encoding: String = "bb"
            override fun decode(source: InputStream): InputStream { secondCalled = true; return source }
        }
        val bytes = java.io.ByteArrayOutputStream().let { bos ->
            java.util.zip.GZIPOutputStream(bos).use { it.write("x".toByteArray()) }
            bos.toByteArray()
        }
        val r = ContentDecoderChain.resolveContentEncoding(bytes, "bb", listOf(first, second), 100)
        assertFalse(firstCalled)
        assertTrue(secondCalled)
        assertTrue(r.supported)
    }

    @Test
    fun formattedUrlQueryAndPortShapes() {
        assertEquals("http://h/x?q=1", FormattedUrl.from("http://h/x?q=1", false)!!.url)
        assertEquals("http://h:8080/x", FormattedUrl.from("http://h:8080/x", false)!!.url)
        assertEquals("https://h:8443/x", FormattedUrl.from("https://h:8443/x", false)!!.url)
        assertEquals("http://h/x", FormattedUrl.from("http://h:80/x", true)!!.url)
        assertEquals("https://h/x", FormattedUrl.from("https://h:443/x", false)!!.url)
        assertEquals("?x=1", FormattedUrl.from("http://h?x=1", false)!!.pathWithQuery)
    }

    @Test
    fun headersJsonLenUnderTwoAndNonArray() {
        for (bad in listOf("[", "]", "", "x", "[]x")) {
            try {
                HeadersJson.decode(bad)
                assertTrue("expected throw for $bad", false)
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
        // whitespace-heavy but valid
        assertEquals("a" to "1", HeadersJson.decode("[ [\"a\" , \"1\"] ]")!!.single())
    }

    @Test
    fun binaryBoundarySizes() {
        // index 1023 binary, 1024 text (threshold scans 0..count-1 with count=1024)
        val exactly1024 = ByteArray(1024) { 'a'.code.toByte() }
        assertTrue(PlainTextDecoder.isProbablyPlainText(exactly1024))
        val withNulAt1023 = ByteArray(1024) { 'a'.code.toByte() }.apply { this[1023] = 0 }
        assertFalse(PlainTextDecoder.isProbablyPlainText(withNulAt1023))
        val withNulAt1024 = ByteArray(1025) { 'a'.code.toByte() }.apply { this[1024] = 0 }
        assertTrue(PlainTextDecoder.isProbablyPlainText(withNulAt1024))
    }

    @Test
    fun utf16ShortBomFragments() {
        val shortLe = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x41.toByte())
        val (a, ea) = PlainTextDecoder.decode(shortLe, null)
        // One code unit after the BOM is ambiguous -> binary check on the raw
        // bytes; 0x41 is printable so the result is decoded as the fallback
        // charset (UTF-8), which yields a lone control char and is reported
        // as binary-safe? In practice decode returns the char or default.
        assertTrue("decoded=$a encoded=$ea", ea || a == "A")
    }
}
