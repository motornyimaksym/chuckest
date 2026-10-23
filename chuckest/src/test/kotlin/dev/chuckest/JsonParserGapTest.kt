package dev.chuckest

import dev.chuckest.internal.format.BodyFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Malformed-input branch coverage for the strict JSON pretty-printer :
 * every bad-token path must return raw verbatim, valid edges format.
 */
class JsonParserGapTest {

    private fun raw(body: String, contentType: String? = "application/json"): String =
        BodyFormatter.format(body, contentType)

    @Test
    fun malformedNumbersFallBackRaw() {
        assertEquals("1.", raw("1."))
        assertEquals("-", raw("-"))
        assertEquals("01", raw("01"))
        assertEquals("1e", raw("1e"))
        assertEquals("1e+", raw("1e+"))
        assertEquals("1.", raw("1."))
        assertEquals(".5", raw(".5"))
        assertEquals("+1", raw("+1"))
        assertEquals("1.2.3", raw("1.2.3"))
    }

    @Test
    fun malformedLiteralsFallBackRaw() {
        assertEquals("tru", raw("tru"))
        assertEquals("trux", raw("trux"))
        assertEquals("fals", raw("fals"))
        assertEquals("nul", raw("nul"))
        assertEquals("tru e", raw("tru e"))
        assertEquals("True", raw("True"))
    }

    @Test
    fun malformedStringsFallBackRaw() {
        assertEquals("\"abc", raw("\"abc"))
        assertEquals("\"a\\", raw("\"a\\"))
        assertEquals("\"a\\q\"", raw("\"a\\q\""))
        assertEquals("\"a\\u12\"", raw("\"a\\u12\""))
        assertEquals("\"a\\u12G4\"", raw("\"a\\u12G4\""))
        assertEquals("\"a\u0001b\"", raw("\"a\u0001b\""))
    }

    @Test
    fun malformedStructuresFallBackRaw() {
        assertEquals("{", raw("{"))
        assertEquals("[", raw("["))
        assertEquals("{\"a\"}", raw("{\"a\"}"))
        assertEquals("{\"a\":}", raw("{\"a\":}"))
        assertEquals("{\"a\":1 2}", raw("{\"a\":1 2}"))
        assertEquals("{\"a\":1,}", raw("{\"a\":1,}"))
        assertEquals("[1,]", raw("[1,]"))
        assertEquals("{\"a\":1", raw("{\"a\":1"))
        assertEquals("[1,2", raw("[1,2"))
        assertEquals("{}x", raw("{}x"))
        assertEquals("[]x", raw("[]x"))
        // Trailing/trailing whitespace is allowed and the JSON still formats.
        assertTrue(raw("{\"a\":1} ").contains("\"a\": 1"))
    }

    @Test
    fun validEdgesStillFormat() {
        assertTrue(raw("{}").contains("{}"))
        assertTrue(raw("[]").contains("[]"))
        assertTrue(raw("{\"a\":1}").contains("\"a\": 1"))
        assertTrue(raw("[1,2]").contains("1,\n  2"))
        assertTrue(raw("{\"a\":\"b\\u0041\"}").contains("\"a\": \"b\\u0041\""))
        assertTrue(raw("{\"a\":-1.5e+3}").contains("\"a\": -1.5e+3"))
        assertTrue(raw("{\"a\":null,\"b\":true,\"c\":false}").contains("\"c\": false"))
    }

    @Test
    fun deepNestingFallsBackRaw() {
        val deep = "[".repeat(520) + "1" + "]".repeat(520)
        assertEquals(deep, raw(deep))
        val ok = "[".repeat(511) + "1" + "]".repeat(511)
        assertTrue(raw(ok).length > ok.length)
    }

    @Test
    fun outputCapFallsBackRaw() {
        // A valid but enormous formatted output (>1M) falls back raw.
        val big = """{"k":"""" + "x".repeat(1_100_000) + """"}"""
        assertEquals(big, raw(big))
    }

    @Test
    fun mediaTypeFamilies() {
        assertEquals("json", BodyFormatter.mediaType("application/json"))
        assertEquals("json", BodyFormatter.mediaType("application/vnd.api+json; charset=utf-8"))
        assertEquals("xml", BodyFormatter.mediaType("text/xml"))
        assertEquals("xml", BodyFormatter.mediaType("application/atom+xml"))
        assertEquals("form", BodyFormatter.mediaType("application/x-www-form-urlencoded"))
        assertEquals("other", BodyFormatter.mediaType("text/plain"))
        assertEquals("other", BodyFormatter.mediaType(null))
        assertEquals("other", BodyFormatter.mediaType(""))
        assertEquals("other", BodyFormatter.mediaType(";"))
    }

    @Test
    fun formatDecodedFlagAndNull() {
        assertEquals("", BodyFormatter.format(null, "application/json"))
        assertEquals("x", BodyFormatter.format("x", "application/json", decoded = false))
        assertEquals("x", BodyFormatter.format("x", "text/plain"))
    }
}
