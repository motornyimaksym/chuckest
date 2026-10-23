package dev.chuckest.internal.support

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the F043 display-line chunker (T-F043 fixtures: 499/500/501
 * char lines, 250k single-line input, CRLF, surrogate pairs at chunk
 * boundaries, Unicode, no character loss).
 */
class DisplayLineChunkerTest {

    private fun textOf(ranges: List<DisplayLine>, source: String) =
        ranges.map { source.substring(it.start, it.end) }

    // ------------------------------------------------------------------
    // Threshold boundaries (T-F043: 499/500/501)
    // ------------------------------------------------------------------

    @Test
    fun textUnderThresholdStaysSingleLine() {
        val text = "a".repeat(499)
        val ranges = DisplayLineChunker.lineRanges(text)
        assertEquals(1, ranges.size)
        assertEquals("a".repeat(499), textOf(ranges, text).single())
    }

    @Test
    fun textOfExactlyThresholdStaysSingleLine() {
        val text = "a".repeat(500)
        val ranges = DisplayLineChunker.lineRanges(text)
        assertEquals(1, ranges.size)
        assertEquals(500, ranges[0].end - ranges[0].start)
    }

    @Test
    fun textOverThresholdSplitsAtThreshold() {
        val text = "a".repeat(501)
        val ranges = DisplayLineChunker.lineRanges(text)
        assertEquals(2, ranges.size)
        assertEquals(listOf(500, 1), ranges.map { it.end - it.start })
        assertEquals(text, textOf(ranges, text).joinToString(""))
    }

    @Test
    fun longLineIsSplitIntoBoundedChunksWithNoLostCharacters() {
        // T-F043: 250k single-line JSON must render as bounded lines without
        // losing characters across chunk boundaries.
        val text = "\"key-${"v".repeat(250_000)}\""
        val ranges = DisplayLineChunker.lineRanges(text)
        val chunks = textOf(ranges, text)
        assertTrue("expected many bounded chunks, got ${ranges.size}", ranges.size > 500)
        assertTrue(
            "every chunk must respect the threshold",
            chunks.all { it.length <= DisplayLineChunker.DEFAULT_THRESHOLD },
        )
        assertEquals("no characters lost or duplicated", text, chunks.joinToString(""))
    }

    @Test
    fun defaultThresholdIsFiveHundred() {
        assertEquals(500, DisplayLineChunker.DEFAULT_THRESHOLD)
    }

    // ------------------------------------------------------------------
    // Newlines (LF, CRLF, CR)
    // ------------------------------------------------------------------

    @Test
    fun realNewlinesEndLinesWithoutTrailingChunks() {
        val ranges = DisplayLineChunker.lineRanges("abc\ndef\nghi")
        assertEquals(listOf("abc", "def", "ghi"), textOf(ranges, "abc\ndef\nghi"))
    }

    @Test
    fun crlfAndLoneCrTerminateLines() {
        assertEquals(
            listOf("abc", "def", "ghi"),
            textOf(DisplayLineChunker.lineRanges("abc\r\ndef\nghi"), "abc\r\ndef\nghi"),
        )
        assertEquals(
            listOf("abc", "def"),
            textOf(DisplayLineChunker.lineRanges("abc\rdef"), "abc\rdef"),
        )
    }

    @Test
    fun consecutiveNewlinesProduceEmptyLines() {
        val ranges = DisplayLineChunker.lineRanges("a\n\nb")
        assertEquals(listOf("a", "", "b"), textOf(ranges, "a\n\nb"))
    }

    @Test
    fun trailingNewlineDoesNotAddAnExtraEmptyLine() {
        val ranges = DisplayLineChunker.lineRanges("abc\n")
        assertEquals(listOf("abc"), textOf(ranges, "abc\n"))
    }

    @Test
    fun lfOnlyTextIsReconstructableByJoiningLines() {
        val text = buildString {
            for (i in 0 until 5) {
                append("line $i of ${"x".repeat(40)}")
                if (i < 4) append('\n')
            }
        }
        val lines = textOf(DisplayLineChunker.lineRanges(text), text)
        assertEquals(text, lines.joinToString("\n"))
    }

    // ------------------------------------------------------------------
    // Unicode and surrogate pairs (T-F043: surrogate pair at boundary)
    // ------------------------------------------------------------------

    @Test
    fun surrogatePairExactlyAtCutBoundaryIsNotSplit() {
        // 499 'a' + one emoji (2 code units) + 'b' = 502 code units. The cut
        // at 500 would fall inside the pair, so it must move back to 499.
        val emoji = "😀"
        assertEquals(2, emoji.length)
        val text = "a".repeat(499) + emoji + "b"
        val ranges = DisplayLineChunker.lineRanges(text)
        val lines = textOf(ranges, text)
        assertEquals(2, lines.size)
        assertEquals("a".repeat(499), lines[0])
        assertEquals(emoji + "b", lines[1])
        assertEquals(text, lines.joinToString(""))
    }

    @Test
    fun multipleSurrogatePairsAcrossChunkBoundariesStayWhole() {
        // 499 'a' then 300 emojis: the first cut at 500 falls inside the
        // first emoji and must move back to 499; every later cut that lands
        // inside a pair moves back as well.
        val text = "a".repeat(499) + "😀".repeat(300)
        val ranges = DisplayLineChunker.lineRanges(text)
        val lines = textOf(ranges, text)
        assertEquals("first cut backs off the emoji pair", "a".repeat(499), lines.first())
        assertEquals("no characters lost", text, lines.joinToString(""))
        for (line in lines) {
            for (i in 0 until line.length) {
                if (Character.isHighSurrogate(line[i])) {
                    assertTrue(
                        "high surrogate without low pair at $i",
                        i + 1 < line.length && Character.isLowSurrogate(line[i + 1]),
                    )
                }
                if (Character.isLowSurrogate(line[i])) {
                    assertTrue(
                        "low surrogate without high pair at $i",
                        i > 0 && Character.isHighSurrogate(line[i - 1]),
                    )
                }
            }
        }
    }

    @Test
    fun unicodeMultiByteTextLosesNoCharacters() {
        val text = ("Пашук " + "😀🚀" + " " + "日本語").repeat(40)
        val ranges = DisplayLineChunker.lineRanges(text)
        val lines = textOf(ranges, text)
        assertEquals(text, lines.joinToString(""))
        assertTrue(lines.all { it.length <= DisplayLineChunker.DEFAULT_THRESHOLD })
    }

    @Test
    fun noOrphanSurrogatesAppearAfterChunking() {
        val text = "x".repeat(499) + "😀" + "y".repeat(600)
        val lines = textOf(DisplayLineChunker.lineRanges(text), text)
        for (line in lines) {
            for (i in 0 until line.length) {
                if (Character.isHighSurrogate(line[i])) {
                    assertTrue("high surrogate without pair at $i", i + 1 < line.length && Character.isLowSurrogate(line[i + 1]))
                }
                if (Character.isLowSurrogate(line[i])) {
                    assertTrue("low surrogate without pair at $i", i > 0 && Character.isHighSurrogate(line[i - 1]))
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Edge inputs
    // ------------------------------------------------------------------

    @Test
    fun emptyTextYieldsNoLines() {
        assertTrue(DisplayLineChunker.lineRanges("").isEmpty())
    }

    @Test
    fun nonPositiveThresholdYieldsNoLines() {
        assertTrue(DisplayLineChunker.lineRanges("abc", threshold = 0).isEmpty())
        assertTrue(DisplayLineChunker.lineRanges("abc", threshold = -1).isEmpty())
    }

    @Test
    fun mixedContentRespectsThresholdAndReconstructs() {
        // Short lines, one 1200-char line, CRLF, Unicode — combined.
        val text = "first line\n" +
            "long: " + "z".repeat(1200) + "\r\n" +
            "unicode: " + "П".repeat(300) + "\n" +
            "last"
        val ranges = DisplayLineChunker.lineRanges(text)
        val lines = textOf(ranges, text)
        assertFalse(ranges.isEmpty())
        assertTrue("every line bounded", lines.all { it.length <= 500 })
        // No character loss: total content equals the source minus newlines.
        assertEquals(
            text.replace("\r\n", "\n").replace("\n", "").length,
            lines.sumOf { it.length },
        )
    }
}
