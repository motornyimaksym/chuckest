package dev.chuckest.internal.support

/**
 * One display line as a half-open [start, end) range into the source text
 * (F043). The concatenation of every line's substring (LF-joined) reproduces
 * the source for LF-only text; no characters are lost, so copy/search across
 * chunk boundaries still works.
 */
internal data class DisplayLine(val start: Int, val end: Int)

/**
 * Pure line-chunking for display (F043).
 *
 * Splits [text] into display lines of at most [threshold] characters:
 * - a real newline (`\n` or `\r`, incl. CRLF) ends a line;
 * - a line longer than [threshold] is cut into parts of at most [threshold]
 * characters;
 * - a cut never splits a surrogate pair (the cut moves back one code unit
 * when it would).
 *
 * The logic is pure Kotlin (no Android types), so it is unit-tested on the
 * JVM. The thin [android.text.Spanned] span-copying that applies these ranges
 * to a [android.text.SpannableStringBuilder] is verified by instrumented tests.
 *
 * This is the single source of truth for the 500-char display chunking;
 * [dev.chuckest.internal.format.BodyFormatter.toDisplayLines] delegates here.
 */
internal object DisplayLineChunker {

    /** Default display chunk threshold (upstream parity, F043). */
    const val DEFAULT_THRESHOLD: Int = 500

    /**
     * Computes the display-line ranges for [text].
     *
     * @param text source text to chunk.
     * @param threshold maximum characters per display line (default 500).
     * @return list of [start, end) ranges, in order; empty for blank input.
     */
    fun lineRanges(text: String, threshold: Int = DEFAULT_THRESHOLD): List<DisplayLine> {
        if (text.isEmpty() || threshold <= 0) return emptyList()
        val lines = ArrayList<DisplayLine>()
        val n = text.length
        var start = 0
        while (start < n) {
            // Find the end of the current line: a newline or the threshold.
            var terminator = -1
            var pos = start
            while (pos < n && pos - start < threshold) {
                val c = text[pos]
                if (c == '\n' || c == '\r') {
                    terminator = pos
                    break
                }
                pos++
            }

            if (terminator >= 0) {
                // Line ends at the newline character (exclusive end = terminator).
                lines.add(DisplayLine(start, terminator))
                var after = terminator + 1
                if (text[terminator] == '\r' && after < n && text[after] == '\n') after++
                start = after
            } else if (pos - start == threshold) {
                // Hit the threshold without a newline: cut here.
                var end = start + threshold
                if (end < n &&
                    Character.isHighSurrogate(text[end - 1]) &&
                    Character.isLowSurrogate(text[end])
                ) {
                    end--
                }
                lines.add(DisplayLine(start, end))
                start = end
            } else {
                // Reached the end of the text.
                lines.add(DisplayLine(start, n))
                start = n
            }
        }
        return lines
    }
}
