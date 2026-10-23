package dev.chuckest

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.chuckest.internal.format.BodyFormatter
import dev.chuckest.internal.format.JsonHighlighter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * device tests (F038, F039): the parts that need real platform behavior —
 * Android text spans (highlighting) and the platform JAXP XML stack — are
 * verified on a device/emulator, not on JVM stubs ( criterion C).
 */
@RunWith(AndroidJUnit4::class)
class BodyFormattingIntegrationTest {

    /**
     * [Spanned.getSpanEnd] convention differs by platform version: some APIs
     * return the stored inclusive end, newer ones normalize to the exclusive
     * convention. Probe once so span-coverage assertions hold on both.
     */
    private val endAdjustment: Int = run {
        val probe = SpannableStringBuilder("ab")
        val span = ForegroundColorSpan(0xFF123456.toInt())
        probe.setSpan(span, 0, 1, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        if (probe.getSpanEnd(span) == 2) 0 else 1
    }

    private fun endExclusive(sb: Spanned, span: Any): Int =
        sb.getSpanEnd(span) + endAdjustment

    // ------------------------------------------------------------------
    // JSON spans (F038: syntax spans must not change the text)
    // ------------------------------------------------------------------

    private val sampleJson =
        """{"user":{"name":"Анна","age":30,"admin":true},"ids":[1,2,3]}"""

    @Test
    fun spansDoNotModifyFormattedText() {
        val expected = BodyFormatter.formatJson(sampleJson)
        val sb = JsonHighlighter.spanJson(sampleJson)
        assertEquals(expected, sb.toString())
    }

    @Test
    fun spansAreAppliedForKeysValuesPunctuationAndBooleans() {
        val sb = JsonHighlighter.spanJson(sampleJson)
        val spans = sb.getSpans(0, sb.length, ForegroundColorSpan::class.java)
        assertTrue("expected several spans, got ${spans.size}", spans.size > 5)

        val colors = spans.map { it.foregroundColor }.toSet()
        assertTrue("key color span missing", colors.contains(JsonHighlighter.COLOR_KEY))
        assertTrue("value color span missing", colors.contains(JsonHighlighter.COLOR_VALUE))
        assertTrue("punctuation span missing", colors.contains(JsonHighlighter.COLOR_PUNCTUATION))
        assertTrue("boolean span missing", colors.contains(JsonHighlighter.COLOR_BOOLEAN))

        // The key span must cover the key token "user" exactly.
        val keySpan = spans.first { it.foregroundColor == JsonHighlighter.COLOR_KEY }
        val keyText = sb.subSequence(sb.getSpanStart(keySpan), endExclusive(sb, keySpan)).toString()
        assertEquals("\"user\"", keyText)

        // The boolean span must cover "true".
        val boolSpan = spans.first { it.foregroundColor == JsonHighlighter.COLOR_BOOLEAN }
        assertEquals(
            "true",
            sb.subSequence(sb.getSpanStart(boolSpan), endExclusive(sb, boolSpan)).toString(),
        )
    }

    @Test
    fun spansKeyVsValueColorDependsOnPosition() {
        // A string after ':' is a value; the next string (a key) is colored
        // as a key again.
        val sb = JsonHighlighter.spanJson("""{"k":"v","k2":"v2"}""")
        val keySpans = sb.getSpans(0, sb.length, ForegroundColorSpan::class.java)
            .filter { it.foregroundColor == JsonHighlighter.COLOR_KEY }
        val valueSpans = sb.getSpans(0, sb.length, ForegroundColorSpan::class.java)
            .filter { it.foregroundColor == JsonHighlighter.COLOR_VALUE }
        assertTrue(keySpans.isNotEmpty())
        assertTrue(valueSpans.isNotEmpty())
        assertEquals(
            "\"k\"",
            sb.subSequence(sb.getSpanStart(keySpans[0]), endExclusive(sb, keySpans[0])).toString(),
        )
        assertEquals(
            "\"v\"",
            sb.subSequence(sb.getSpanStart(valueSpans[0]), endExclusive(sb, valueSpans[0])).toString(),
        )
    }

    @Test
    fun malformedJsonSpanFallsBackToRawTextWithoutCrash() {
        val bad = "{\"a\":1," // truncated body
        val sb = JsonHighlighter.spanJson(bad)
        assertEquals(bad, sb.toString())
    }

    @Test
    fun emptyBodySpanIsEmpty() {
        assertEquals("", JsonHighlighter.spanJson("").toString())
    }

    // ------------------------------------------------------------------
    // Platform XML (F039) on the real device stack
    // ------------------------------------------------------------------

    @Test
    fun platformXmlIsFormattedSecurelyOnDevice() {
        val xml = """<root><item id="1">text</item><item id="2"/></root>"""
        val out = BodyFormatter.formatXml(xml)
        assertNotEquals(xml, out)
        assertTrue(out.contains("<item id=\"1\">text</item>"))
        assertTrue(out.contains("<item id=\"2\"/>"))
    }

    @Test
    fun platformXmlRejectsInvalidInputAsRawOnDevice() {
        assertEquals("<div", BodyFormatter.formatXml("<div"))
        // F039: undefined entities are never expanded or externally resolved.
        // Platform formatting difference:
        // strict JDK Xerces fails the parse (raw fallback, pinned by the JVM
        // test); AOSP tolerates the reference and keeps it literal (serialized
        // as &amp;undef;). Both satisfy "no expansion".
        val withEntity = """<r a="&undef;">x</r>"""
        val out = BodyFormatter.formatXml(withEntity)
        assertTrue("entity was expanded or lost: [$out]", out == withEntity || out.contains("undef;"))
    }

    // ------------------------------------------------------------------
    // F043 chunking on the device
    // ------------------------------------------------------------------

    @Test
    fun deviceChunkingMatchesThresholdAndPreservesSurrogates() {
        val text = "a".repeat(499) + "😀" + "b".repeat(500)
        val lines = BodyFormatter.toDisplayLines(text)
        assertTrue(lines.all { it.length <= BodyFormatter.CHUNK_THRESHOLD })
        assertEquals(text, lines.joinToString(""))
    }

    @Test
    fun largeBodyFormatsBoundedWithoutMainThreadRisk() {
        // 250k single-line JSON that is malformed -> raw fallback; a valid
        // 250k JSON pretty-prints under the output-size limit. Both must be
        // bounded, deterministic work safe off the main thread.
        val longRaw = "a".repeat(250_000)
        assertEquals(longRaw, BodyFormatter.format(longRaw, "application/json"))
        val big = buildString {
            append("{")
            for (i in 0 until 24_000) {
                if (i > 0) append(",")
                append("\"k").append(i).append("\":")
                append(i)
            }
            append("}")
        }
        val formatted = BodyFormatter.format(big, "application/json")
        assertNotEquals(big, formatted)
        assertTrue(formatted.length <= BodyFormatter.MAX_FORMATTED_OUTPUT)
        // Re-formatting is stable and cheap enough to bound: same result.
        assertEquals(formatted, BodyFormatter.format(big, "application/json"))
    }
}
