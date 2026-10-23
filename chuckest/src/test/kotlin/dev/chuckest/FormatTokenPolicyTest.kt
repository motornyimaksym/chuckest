package dev.chuckest

import dev.chuckest.internal.format.BodyFormatter
import dev.chuckest.internal.format.JsonTokenType
import dev.chuckest.internal.format.indexOfNextUnescapedQuote
import dev.chuckest.internal.format.nextJsonToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * pure token/policy unit tests for the body formatters (F038, F039,
 * F043). Runs on the JVM: JSON pretty-print is a strict tokenizer (no Gson),
 * XML uses the platform JAXP stack (JDK), form parsing uses
 * [java.net.URLDecoder] — all deterministic, no Android stubs involved.
 */
class FormatTokenPolicyTest {

    // ------------------------------------------------------------------
    // JSON pretty-print: structure and verbatim preservation (F038)
    // ------------------------------------------------------------------

    @Test
    fun prettyPrintsNestedObjectWithVerbatimStringsAndNumbers() {
        val input = """{"a":1,"b":{"c":[true,null,1.5e+3]},"d":"\"x\"\\","e":"Привіт"}"""
        val expected = """
            {
              "a": 1,
              "b": {
                "c": [
                  true,
                  null,
                  1.5e+3
                ]
              },
              "d": "\"x\"\\",
              "e": "Привіт"
            }
        """.trimIndent()
        assertEquals(expected, BodyFormatter.formatJson(input))
    }

    @Test
    fun largeIntegerIdsSurviveWithoutDoubleConversion() {
        val input = """{"id":9007199254740993,"big":123456789012345678901,"neg":-12345678901234567890}"""
        val out = BodyFormatter.formatJson(input)
        assertTrue(out.contains("\"id\": 9007199254740993"))
        assertTrue(out.contains("\"big\": 123456789012345678901"))
        assertTrue(out.contains("\"neg\": -12345678901234567890"))
    }

    @Test
    fun exponentNumbersArePreservedVerbatim() {
        val input = "[1.5e+3,-0.001,1E-2,10]"
        val out = BodyFormatter.formatJson(input)
        assertTrue(out.contains("1.5e+3"))
        assertTrue(out.contains("-0.001"))
        assertTrue(out.contains("1E-2"))
    }

    @Test
    fun duplicateKeysArePreservedInOrder() {
        val input = """{"a":1,"a":2,"b":0}"""
        val out = BodyFormatter.formatJson(input)
        val firstA = out.indexOf("\"a\": 1")
        val secondA = out.indexOf("\"a\": 2")
        assertTrue(firstA >= 0)
        assertTrue(secondA in (firstA + 1)..out.length)
    }

    @Test
    fun minifiedInputBecomesPrettyPrinted() {
        val input = """{"k":{"l":[1,2]}}"""
        assertEquals("""{
              |  "k": {
              |    "l": [
              |      1,
              |      2
              |    ]
              |  }
              |}""".trimMargin(), BodyFormatter.formatJson(input))
    }

    @Test
    fun emptyAndScalarBodies() {
        assertEquals("", BodyFormatter.formatJson(""))
        assertEquals("null", BodyFormatter.formatJson("null"))
        assertEquals("42", BodyFormatter.formatJson("42"))
        assertEquals("   ", BodyFormatter.formatJson("   "))
    }

    // --- JSON malformed inputs fall back to the raw text (F038) ---

    @Test
    fun malformedJsonReturnsRawTextUnchanged() {
        val cases = listOf(
            """{"a":1""",           // truncated
            """{"a":1}x""",         // trailing data
            """{'a':1}""",          // single quotes
            """{"a":01}""",         // leading zero
            """{"a":1.2.3}""",      // double dot
            """a: 1""",             // bare value
            """{"a" 1}""",          // missing colon
            """{"a":1,}""",         // trailing comma
            """{"a": "unterminated}""",
            """{"a": "bad escape \q"}""",
            """{"a": "\u12z9"}""",  // bad \u escape
            """[1,2""",             // truncated array
        )
        for (c in cases) {
            assertEquals("expected raw fallback for: $c", c, BodyFormatter.formatJson(c))
        }
    }

    @Test
    fun deepNestingBeyondLimitFallsBackToRaw() {
        val tooDeep = "[".repeat(BodyFormatter.MAX_JSON_DEPTH + 1) + "]".repeat(BodyFormatter.MAX_JSON_DEPTH + 1)
        assertEquals(tooDeep, BodyFormatter.formatJson(tooDeep))
        val ok = "[".repeat(BodyFormatter.MAX_JSON_DEPTH) + "]".repeat(BodyFormatter.MAX_JSON_DEPTH)
        assertNotEquals(ok, BodyFormatter.formatJson(ok))
    }

    // ------------------------------------------------------------------
    // XML formatting (F039): platform JAXP, secure, no external entities
    // ------------------------------------------------------------------

    @Test
    fun validXmlIsIndentedWithTwoSpaces() {
        val xml = "<root><a>text</a><b/></root>"
        val out = BodyFormatter.formatXml(xml)
        assertNotEquals(xml, out)
        // The platform transformer prepends an XML declaration; structure and
        // the 2-space indent of the element tree are the contract.
        assertTrue(out.contains("\n<root>"))
        assertTrue(out.contains("\n  <a>text</a>"))
        assertTrue(out.contains("<b/>"))
        assertTrue(out.trimEnd().endsWith("</root>"))
    }

    @Test
    fun xmlAttributesArePreserved() {
        val xml = """<r a="1" b="x y"><i id="z"/></r>"""
        val out = BodyFormatter.formatXml(xml)
        assertNotEquals(xml, out)
        assertTrue(out.contains("a=\"1\""))
        assertTrue(out.contains("b=\"x y\""))
        assertTrue(out.contains("id=\"z\""))
    }

    @Test
    fun invalidXmlReturnsRawText() {
        assertEquals("<div", BodyFormatter.formatXml("<div"))
        assertEquals("</orphan>", BodyFormatter.formatXml("</orphan>"))
        assertEquals("", BodyFormatter.formatXml(""))
        assertEquals("  ", BodyFormatter.formatXml("  "))
    }

    @Test
    fun doctypeAndExternalEntitiesAreRejectedAsRaw() {
        // disallow-doctype-decl (secure parsing): any DOCTYPE -> raw fallback
        val withDoctype = """<?xml version="1.0"?><!DOCTYPE r><r/>"""
        assertEquals(withDoctype, BodyFormatter.formatXml(withDoctype))
        // Undefined entity reference: no expansion, parse fails -> raw
        val withEntity = """<r a="&undef;">x</r>"""
        assertEquals(withEntity, BodyFormatter.formatXml(withEntity))
    }

    // ------------------------------------------------------------------
    // form-urlencoded (F039)
    // ------------------------------------------------------------------

    @Test
    fun formBasicPairs() {
        assertEquals("a: 1\nb: 2", BodyFormatter.formatUrlEncodedForm("a=1&b=2"))
    }

    @Test
    fun formPlusAndPercentEscapesDecode() {
        assertEquals("q: hello world", BodyFormatter.formatUrlEncodedForm("q=hello+world"))
        val word = "привіт"
        val percent = word.toByteArray(StandardCharsets.UTF_8)
            .joinToString("") { b -> "%" + (b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0') }
        assertEquals("s: $word", BodyFormatter.formatUrlEncodedForm("s=$percent"))
    }

    @Test
    fun formEqualsInsideValueIsPreserved() {
        assertEquals("a: b=c", BodyFormatter.formatUrlEncodedForm("a=b=c"))
    }

    @Test
    fun formRepeatedKeysAndEmptyValues() {
        assertEquals("k: 1\nk: 2", BodyFormatter.formatUrlEncodedForm("k=1&k=2"))
        assertEquals("a: \nb: 2", BodyFormatter.formatUrlEncodedForm("a=&b=2"))
        assertEquals("flag: \nx: 1", BodyFormatter.formatUrlEncodedForm("flag&x=1"))
    }

    @Test
    fun formBadPercentEscapeReturnsRaw() {
        assertEquals("x=%zz", BodyFormatter.formatUrlEncodedForm("x=%zz"))
        assertEquals("x=abc%", BodyFormatter.formatUrlEncodedForm("x=abc%"))
    }

    @Test
    fun formBlankIsIdentity() {
        assertEquals("", BodyFormatter.formatUrlEncodedForm(""))
        assertEquals("  ", BodyFormatter.formatUrlEncodedForm("  "))
    }

    // ------------------------------------------------------------------
    // Dispatcher policy (content-type + decoded state, F038/F039)
    // ------------------------------------------------------------------

    @Test
    fun dispatcherSelectsFormatterByContentType() {
        assertEquals(
            "{\n  \"a\": 1\n}",
            BodyFormatter.format("""{"a":1}""", "application/json; charset=utf-8"),
        )
        assertEquals(
            "{\n  \"a\": 1\n}",
            BodyFormatter.format("""{"a":1}""", "text/json"),
        )
        assertEquals(
            "{\n  \"a\": 1\n}",
            BodyFormatter.format("""{"a":1}""", "application/vnd.api+json"),
        )
        val xml = "<r><a/></r>"
        assertNotEquals(xml, BodyFormatter.format(xml, "application/xml"))
        assertNotEquals(xml, BodyFormatter.format(xml, "application/rss+xml"))
        assertEquals("a: 1", BodyFormatter.format("a=1", "application/x-www-form-urlencoded"))
    }

    @Test
    fun dispatcherLeavesUnknownOrUndecodedBodiesUnchanged() {
        assertEquals("abc", BodyFormatter.format("abc", "text/plain"))
        // No Content-Type: no guessing from the body content.
        assertEquals("""{"a":1}""", BodyFormatter.format("""{"a":1}""", null))
        // Encoded/binary capture: never format.
        assertEquals("""{"a":1}""", BodyFormatter.format("""{"a":1}""", "application/json", decoded = false))
        // Absent bodies.
        assertEquals("", BodyFormatter.format("", "application/json"))
        assertEquals("", BodyFormatter.format(null, "application/json"))
    }

    @Test
    fun mediaTypeClassification() {
        assertEquals("json", BodyFormatter.mediaType("application/json; charset=utf-8"))
        assertEquals("json", BodyFormatter.mediaType("TEXT/JSON"))
        assertEquals("json", BodyFormatter.mediaType("application/hal+json"))
        assertEquals("xml", BodyFormatter.mediaType("text/xml"))
        assertEquals("xml", BodyFormatter.mediaType("application/atom+xml"))
        assertEquals("form", BodyFormatter.mediaType("application/x-www-form-urlencoded"))
        assertEquals("other", BodyFormatter.mediaType("text/plain"))
        assertEquals("other", BodyFormatter.mediaType(null))
        assertEquals("other", BodyFormatter.mediaType(""))
        assertEquals("other", BodyFormatter.mediaType(";charset=utf-8"))
    }

    // ------------------------------------------------------------------
    // F043 long-line chunking
    // ------------------------------------------------------------------

    @Test
    fun chunkThresholdBoundaries499_500_501() {
        assertEquals(1, BodyFormatter.toDisplayLines("a".repeat(499)).size)
        val lines500 = BodyFormatter.toDisplayLines("a".repeat(500))
        assertEquals(1, lines500.size)
        assertEquals(500, lines500[0].length)
        val lines501 = BodyFormatter.toDisplayLines("a".repeat(501))
        assertEquals(2, lines501.size)
        assertEquals(500, lines501[0].length)
        assertEquals(1, lines501[1].length)
    }

    @Test
    fun newlinesEndLinesIncludingCrlf() {
        assertEquals(listOf("abc", "def", "ghi"), BodyFormatter.toDisplayLines("abc\r\ndef\nghi"))
        assertEquals(listOf("abc", "def"), BodyFormatter.toDisplayLines("abc\rdef"))
        // CRLF at the chunk boundary: the threshold cut still applies.
        val text = "x".repeat(499) + "\r\n" + "y".repeat(500)
        val lines = BodyFormatter.toDisplayLines(text)
        assertEquals(2, lines.size)
        assertEquals("x".repeat(499), lines[0])
        assertEquals("y".repeat(500), lines[1])
    }

    @Test
    fun chunkBoundaryNeverSplitsASurrogatePair() {
        val emoji = "😀" // high + low surrogate at indices 499..500
        val text = "a".repeat(499) + emoji + "b".repeat(500)
        val lines = BodyFormatter.toDisplayLines(text)
        assertTrue(lines.size >= 2)
        for (line in lines) {
            assertTrue("line too long: ${line.length}", line.length <= BodyFormatter.CHUNK_THRESHOLD)
            assertFalse(
                "line starts with a lone low surrogate",
                line.isNotEmpty() && Character.isLowSurrogate(line[0]),
            )
        }
        assertEquals(text, lines.joinToString(""))
    }

    @Test
    fun longSingleLineJsonChunksWithoutLosingCharacters() {
        val single = "0123456789".repeat(25_000) // 250_000 chars, no newlines
        val lines = BodyFormatter.toDisplayLines(single)
        assertEquals(500, lines.size)
        assertTrue(lines.all { it.length <= BodyFormatter.CHUNK_THRESHOLD })
        assertEquals(single, lines.joinToString(""))
    }

    @Test
    fun emptyTextYieldsNoLines() {
        assertTrue(BodyFormatter.toDisplayLines("").isEmpty())
    }

    // ------------------------------------------------------------------
    // JsonHighlighter pure token scanning (JVM-testable core)
    // ------------------------------------------------------------------

    @Test
    fun nextJsonTokenFindsEarliestToken() {
        val (index, type) = nextJsonToken("""{"k": "v"}""")
        assertEquals(0, index)
        assertEquals(JsonTokenType.OBJECT, type)

        // From index 2 the earliest token is the key's closing quote.
        val (quoteIndex, quoteType) = nextJsonToken("""{"k": "v"}""", 2)
        assertEquals(3, quoteIndex)
        assertEquals(JsonTokenType.STRING, quoteType)

        val (colonIndex, colonType) = nextJsonToken("""{"k": "v"}""", 4)
        assertEquals(4, colonIndex)
        assertEquals(JsonTokenType.KEY_SEPARATOR, colonType)

        val (arrIndex, arrType) = nextJsonToken("[1,2]")
        assertEquals(0, arrIndex)
        assertEquals(JsonTokenType.ARRAY, arrType)

        val (noneIndex, noneType) = nextJsonToken("hello")
        assertEquals(-1, noneIndex)
        assertEquals(JsonTokenType.NONE, noneType)
    }

    @Test
    fun booleansMatchCaseInsensitively() {
        val (index, type) = nextJsonToken("True")
        assertEquals(0, index)
        assertEquals(JsonTokenType.BOOLEAN, type)

        val (falseIndex, falseType) = nextJsonToken("true and false", 5)
        assertEquals(9, falseIndex)
        assertEquals(JsonTokenType.BOOLEAN, falseType)
    }

    @Test
    fun unescapedQuoteScanning() {
        // "a\"b" — the quote at index 3 is escaped by the backslash at 2.
        assertEquals(5, indexOfNextUnescapedQuote("\"a\\\"b\"", 1))
        // "a" "b" — the first quote after the start is at index 2.
        assertEquals(2, indexOfNextUnescapedQuote("\"a\" \"b\"", 1))
        assertEquals(-1, indexOfNextUnescapedQuote("\"abc", 1))
        assertEquals(-1, indexOfNextUnescapedQuote("", 1))
    }

    @Test
    fun formatDoesNotMutateStoredRawText() {
        // Kotlin strings are immutable, but assert the contract explicitly:
        // the same raw body can be formatted repeatedly with the same result,
        // and the raw remains byte-identical (copy/export source of truth).
        val raw = """{"n":123,"s":"x"}"""
        val first = BodyFormatter.format(raw, "application/json")
        val second = BodyFormatter.format(raw, "application/json")
        assertEquals(first, second)
        assertEquals("""{"n":123,"s":"x"}""", raw)
    }
}
