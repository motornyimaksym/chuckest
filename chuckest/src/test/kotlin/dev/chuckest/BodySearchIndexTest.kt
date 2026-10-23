package dev.chuckest

import dev.chuckest.internal.search.BodySearchIndex
import dev.chuckest.internal.search.SearchMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the F041/F042 literal body-search index (upstream parity:
 * `SearchHighlightUtil.indicesOf` = Pattern.quote + IGNORE_CASE).
 */
class BodySearchIndexTest {

    private fun offsets(matches: List<SearchMatch>, line: Int): List<Int> =
        matches.filter { it.lineIndex == line }.map { it.charOffset }

    // ------------------------------------------------------------------
    // Literal semantics (regex metacharacters match themselves)
    // ------------------------------------------------------------------

    @Test
    fun dotIsLiteralNotWildcard() {
        val lines = listOf("xayb", "axb")
        val matches = BodySearchIndex.find("a.b", lines)
        // "a.b" must match the literal "a.b" — neither line contains it.
        assertTrue(matches.isEmpty())
        assertEquals(1, BodySearchIndex.find("xayb", listOf("xayb")).size)
    }

    @Test
    fun regexMetacharactersMatchThemselves() {
        val lines = listOf("cost: a+b*c", "cost: abc")
        val matches = BodySearchIndex.find("a+b*c", lines)
        assertEquals(listOf(6), offsets(matches, 0))
        assertTrue(matches.none { it.lineIndex == 1 })
    }

    @Test
    fun bracketsAndParensAreLiteral() {
        val lines = listOf("(x)[y]{z}?^$.|\\")
        val query = "(x)[y]{z}?^$.|\\"
        val matches = BodySearchIndex.find(query, lines)
        assertEquals(listOf(0), offsets(matches, 0))
    }

    // ------------------------------------------------------------------
    // Case behavior (ASCII and Unicode)
    // ------------------------------------------------------------------

    @Test
    fun asciiSearchIsCaseInsensitive() {
        val lines = listOf("Hello HELLO hello")
        val matches = BodySearchIndex.find("hello", lines)
        assertEquals(listOf(0, 6, 12), offsets(matches, 0))
    }

    @Test
    fun unicodeSearchIsCaseInsensitive() {
        val lines = listOf("Привіт ПРИВІТ привіт")
        val matches = BodySearchIndex.find("ПРИВІТ", lines)
        assertEquals(listOf(0, 7, 14), offsets(matches, 0))
    }

    @Test
    fun unicodeSearchDoesNotConfuseSimilarLetters() {
        val lines = listOf("aaa")
        assertTrue(BodySearchIndex.find("А", lines).isEmpty()) // Cyrillic А ≠ Latin a
    }

    // ------------------------------------------------------------------
    // Occurrences
    // ------------------------------------------------------------------

    @Test
    fun repeatedOccurrencesWithinOneLineAreAllFound() {
        val matches = BodySearchIndex.find("ab", listOf("ababab"))
        assertEquals(listOf(0, 2, 4), offsets(matches, 0))
    }

    @Test
    fun overlappingOccurrencesAreNonOverlappingLikeUpstream() {
        // Upstream Regex.findAll is non-overlapping: "aaa" in "aaaa" -> 1 hit.
        val matches = BodySearchIndex.find("aaa", listOf("aaaa"))
        assertEquals(listOf(0), offsets(matches, 0))
    }

    @Test
    fun occurrencesAcrossLinesGetCorrectLineIndexes() {
        val lines = listOf("no match here", "x target x target", "target", "none")
        val matches = BodySearchIndex.find("target", lines)
        assertEquals(listOf(2, 11), offsets(matches, 1))
        assertEquals(listOf(0), offsets(matches, 2))
        assertEquals(3, matches.size)
    }

    @Test
    fun utf16OffsetsCountCodeUnitsNotCodePoints() {
        // Emoji is 2 UTF-16 units; "xy" starts at code-unit index 2.
        val lines = listOf("😀xy")
        val matches = BodySearchIndex.find("xy", lines)
        assertEquals(listOf(2), offsets(matches, 0))
    }

    // ------------------------------------------------------------------
    // Ignored queries and empty results
    // ------------------------------------------------------------------

    @Test
    fun blankQueryIsIgnored() {
        assertTrue(BodySearchIndex.find("", listOf("abc")).isEmpty())
        assertTrue(BodySearchIndex.find("   ", listOf("abc")).isEmpty())
    }

    @Test
    fun singleCharacterQueryIsIgnored() {
        assertTrue(BodySearchIndex.find("a", listOf("abc")).isEmpty())
    }

    @Test
    fun twoCharacterQueryIsAccepted() {
        assertEquals(1, BodySearchIndex.find("ab", listOf("abc")).size)
    }

    @Test
    fun noMatchesYieldsEmptyList() {
        assertTrue(BodySearchIndex.find("zzz", listOf("abc", "def")).isEmpty())
    }

    @Test
    fun emptyLinesYieldsEmptyList() {
        assertTrue(BodySearchIndex.find("ab", emptyList()).isEmpty())
    }

    // ------------------------------------------------------------------
    // Large body (F043/F041: bounded search on a 250k-char corpus)
    // ------------------------------------------------------------------

    @Test
    fun largeBodySearchFindsMatchesWithinBudget() {
        // 500 display lines x 500 chars = 250k chars (the F043 big body),
        // with "needle" appearing once per line.
        val lines = List(500) { line ->
            "needle " + "x".repeat(494) + "end"
        }
        val start = System.nanoTime()
        val matches = BodySearchIndex.find("needle", lines)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertEquals(500, matches.size)
        assertTrue("search on 250k chars too slow: ${elapsedMs}ms", elapsedMs < 5_000)
        println("BodySearchIndex 250k chars: ${elapsedMs}ms, ${matches.size} matches")
    }

    // ------------------------------------------------------------------
    // Cyclic navigation (F042, upstream formulas)
    // ------------------------------------------------------------------

    @Test
    fun nextWrapsForward() {
        assertEquals(1, BodySearchIndex.nextIndex(0, 3, forward = true))
        assertEquals(2, BodySearchIndex.nextIndex(1, 3, forward = true))
        assertEquals(0, BodySearchIndex.nextIndex(2, 3, forward = true))
    }

    @Test
    fun previousWrapsBackward() {
        assertEquals(2, BodySearchIndex.nextIndex(0, 3, forward = false))
        assertEquals(1, BodySearchIndex.nextIndex(2, 3, forward = false))
        assertEquals(0, BodySearchIndex.nextIndex(1, 3, forward = false))
    }

    @Test
    fun nextFromInitialIndexGoesToFirstMatch() {
        assertEquals(0, BodySearchIndex.nextIndex(-1, 3, forward = true))
    }

    @Test
    fun previousFromInitialIndexUsesUpstreamQuirk() {
        // Upstream: abs(-1 - 1 + size) % size = size - 2.
        assertEquals(1, BodySearchIndex.nextIndex(-1, 3, forward = false))
        assertEquals(0, BodySearchIndex.nextIndex(-1, 2, forward = false))
    }

    @Test
    fun navigationWithSingleMatchStaysOnSameIndex() {
        assertEquals(0, BodySearchIndex.nextIndex(0, 1, forward = true))
        assertEquals(0, BodySearchIndex.nextIndex(0, 1, forward = false))
    }

    @Test
    fun navigationWithNoMatchesReturnsMinusOne() {
        assertEquals(-1, BodySearchIndex.nextIndex(-1, 0, forward = true))
        assertEquals(-1, BodySearchIndex.nextIndex(-1, -3, forward = false))
    }
}
