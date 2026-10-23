package dev.chuckest.internal.search

import java.util.regex.Pattern

/**
 * One search hit: the [lineIndex] of the display line (0-based index into the
 * payload item list) and the [charOffset] in UTF-16 code units where the literal
 * match starts inside that line's text (F041).
 */
internal data class SearchMatch(
    val lineIndex: Int,
    val charOffset: Int,
)

/**
 * Literal, case-insensitive body search model (F041/F042, upstream parity).
 *
 * The pinned upstream semantics (`SearchHighlightUtil.indicesOf`) are:
 * - the query is treated as a **literal** string: `Pattern.quote(query)` so
 * regex metacharacters (`+ * [ ]. ? ^ $ { } | \`) match themselves;
 * - matching is **case-insensitive** for ASCII and Unicode
 * (`CASE_INSENSITIVE | UNICODE_CASE`);
 * - a blank query or a query of length <= 1 is ignored
 * (upstream `NUMBER_OF_IGNORED_SYMBOLS = 1`);
 * - matches are reported per display line, at UTF-16 code-unit offsets into
 * that line, so they map directly to Spannable span positions.
 *
 * Indexing is pure Kotlin/JVM (no Android types) so it is unit-tested on the
 * JVM; span painting lives in [SearchHighlighter] and is verified on device.
 */
internal object BodySearchIndex {

    /** Upstream: queries of length <= 1 are ignored (F041). */
    const val MIN_QUERY_LENGTH: Int = 2

    private val literalPatternCache = object {
        // `quoted` pattern cache: the quoted form is immutable for a given
        // query, so we can cache the compiled Pattern. ConcurrentHashMap
        // because several activities/worker threads may search at once.
        private val cache = java.util.concurrent.ConcurrentHashMap<String, Pattern>()
        fun forQuery(query: String): Pattern = cache.getOrPut(query) {
            Pattern.compile(Pattern.quote(query), Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
        }
    }

    /**
     * Finds every literal, case-insensitive occurrence of [query] in [lines].
     *
     * @param lines display-line texts (one entry per body line item).
     * @return one [SearchMatch] per occurrence, in reading order (line, then
     * offset within the line); empty for blank/short queries or no matches.
     */
    fun find(query: String, lines: List<String>): List<SearchMatch> {
        if (query.isBlank() || query.length < MIN_QUERY_LENGTH) return emptyList()
        val pattern = literalPatternCache.forQuery(query)
        val matches = ArrayList<SearchMatch>()
        lines.forEachIndexed { lineIndex, line ->
            val matcher = pattern.matcher(line)
            var offset = 0
            while (matcher.find(offset)) {
                matches += SearchMatch(lineIndex, matcher.start())
                offset = matcher.end()
            }
        }
        return matches
    }

    /**
     * Cyclic navigation index (F042, upstream parity).
     *
     * Mirrors the pinned `TransactionPayloadFragment.onSearchScrollerButtonClick`
     * formulas exactly:
     * - next: `(current + 1) % size`;
     * - previous: `abs(current - 1 + size) % size` — including the upstream
     * quirk that the first `previous` press from `current == -1` lands on
     * `size - 2`, not the last match;
     * - `size <= 0` → -1 (no matches to navigate).
     */
    fun nextIndex(current: Int, size: Int, forward: Boolean): Int {
        if (size <= 0) return -1
        return if (forward) {
            (current + 1) % size
        } else {
            Math.abs(current - 1 + size) % size
        }
    }
}
