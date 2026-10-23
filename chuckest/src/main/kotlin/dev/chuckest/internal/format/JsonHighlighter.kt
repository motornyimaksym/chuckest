package dev.chuckest.internal.format

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan

/**
 * JSON syntax highlighting for the payload view (F038).
 *
 * The highlighting runs over the PRETTY-PRINTED text (see
 * [BodyFormatter.formatJson]) and only applies [ForegroundColorSpan]s — the
 * displayed text is never altered by spans, so copy/clipboard always yields
 * the clean formatted string (F040). Malformed input falls back to the raw
 * text (via [BodyFormatter.formatJson]) and is highlighted best-effort.
 *
 * The token scanning is pure Kotlin ([nextJsonToken],
 * [indexOfNextUnescapedQuote], [JsonTokenType]) and is unit-tested on the
 * JVM; [JsonHighlighter.spanJson] itself needs Android text spans and is
 * verified by instrumented tests.
 *
 * Mirrors the pinned upstream span state machine (token set, key/value
 * color rule, stop-on-incomplete-string), minus Gson and AndroidX resources:
 * colors are fixed constants (no `Context`, no `R.color`), keeping the
 * zero-extra-dependency contract.
 */

/** Token families recognized by the highlighter. */
internal enum class JsonTokenType {
    STRING,
    ARRAY,
    OBJECT,
    KEY_SEPARATOR,
    VALUE_SEPARATOR,
    BOOLEAN,
    NONE,
    ;

    internal val delimiters: Set<String>
        get() = when (this) {
            STRING -> setOf("\"")
            ARRAY -> setOf("[", "]")
            OBJECT -> setOf("{", "}")
            KEY_SEPARATOR -> setOf(":")
            VALUE_SEPARATOR -> setOf(",")
            BOOLEAN -> setOf("true", "false")
            NONE -> emptySet()
        }

    companion object {
        internal val allDelimiters: List<String> =
            values().flatMap { it.delimiters }.distinct()
    }
}

/**
 * Finds the earliest JSON highlight token at or after [startIndex] in [text].
 *
 * Returns the token's start index and its type, or `(-1, JsonTokenType.NONE)`
 * when no token remains. Scans the whole text (strings included), exactly
 * like the pinned upstream: this is cosmetic highlighting, and spans never
 * change the underlying text (F038). Boolean words match case-insensitively
 * (upstream parity).
 */
internal fun nextJsonToken(text: String, startIndex: Int = 0): Pair<Int, JsonTokenType> {
    var bestIndex = -1
    var bestType: JsonTokenType? = null
    for (delimiter in JsonTokenType.allDelimiters) {
        val found = text.indexOf(delimiter, startIndex, ignoreCase = delimiter == "true" || delimiter == "false")
        if (found >= 0 && (bestIndex < 0 || found < bestIndex)) {
            bestIndex = found
            bestType = delimiterToType(delimiter)
        }
    }
    return if (bestIndex < 0) -1 to JsonTokenType.NONE else bestIndex to (bestType ?: JsonTokenType.NONE)
}

private fun delimiterToType(delimiter: String): JsonTokenType = when (delimiter) {
    "\"" -> JsonTokenType.STRING
    "[", "]" -> JsonTokenType.ARRAY
    "{", "}" -> JsonTokenType.OBJECT
    ":" -> JsonTokenType.KEY_SEPARATOR
    "," -> JsonTokenType.VALUE_SEPARATOR
    "true", "false" -> JsonTokenType.BOOLEAN
    else -> JsonTokenType.NONE
}

/**
 * Index of the next unescaped `"` in [text] at or after [startIndex]
 * (a `"` preceded by a backslash is part of an escape and is skipped), or -1
 * when the string is unterminated.
 */
internal fun indexOfNextUnescapedQuote(text: String, startIndex: Int = 0): Int {
    var index = text.indexOf('"', startIndex)
    while (index in startIndex until text.length) {
        if (text[index] == '"' && (index == 0 || text[index - 1] != '\\')) return index
        index = text.indexOf('"', index + 1)
    }
    return -1
}

/**
 * Applies JSON syntax spans to the pretty-printed form of [raw].
 *
 * Color model (fixed constants, no resources — see class KDoc):
 * - whole text gets [JsonHighlighter.COLOR_NUMBER] first, so numbers and
 * `null` literals keep that color;
 * - punctuation (`{ } [ ] : ,`) — [JsonHighlighter.COLOR_PUNCTUATION];
 * - `true`/`false` — [JsonHighlighter.COLOR_BOOLEAN];
 * - strings — [JsonHighlighter.COLOR_KEY] when the previous token makes them
 * a key (after `{`, `[`, `,` or at start), [JsonHighlighter.COLOR_VALUE]
 * otherwise (after `:`).
 *
 * If a string token has no closing unescaped quote (truncated body),
 * highlighting stops at that point and the spannable is returned as-is.
 */
internal object JsonHighlighter {

    const val COLOR_KEY: Int = 0xFF1A7F37.toInt()
    const val COLOR_VALUE: Int = 0xFFC43E00.toInt()
    const val COLOR_NUMBER: Int = 0xFF005CC5.toInt()
    const val COLOR_PUNCTUATION: Int = 0xFF5A5A5A.toInt()
    const val COLOR_BOOLEAN: Int = 0xFF6F2DBD.toInt()

    fun spanJson(raw: CharSequence): SpannableStringBuilder {
        val pretty = BodyFormatter.formatJson(raw.toString())
        val sb = SpannableStringBuilder(pretty)
        setColor(sb, 0, pretty.length, COLOR_NUMBER)

        var lastType: JsonTokenType? = null
        var index = 0
        while (index < pretty.length) {
            val (tokenIndex, tokenType) = nextJsonToken(pretty, index)
            if (tokenIndex < 0) break
            when (tokenType) {
                JsonTokenType.BOOLEAN -> {
                    val word = pretty.substring(tokenIndex, minOf(tokenIndex + 5, pretty.length))
                    val len = if (word.lowercase().startsWith("t")) 4 else 5
                    val end = tokenIndex + len - 1
                    setColor(sb, tokenIndex, minOf(end, pretty.length - 1), COLOR_BOOLEAN)
                    index = end + 1
                }

                JsonTokenType.ARRAY,
                JsonTokenType.OBJECT,
                JsonTokenType.KEY_SEPARATOR,
                JsonTokenType.VALUE_SEPARATOR -> {
                    setColor(sb, tokenIndex, tokenIndex, COLOR_PUNCTUATION)
                    index = tokenIndex + 1
                }

                JsonTokenType.STRING -> {
                    val color =
                        if (lastType == null ||
                            lastType == JsonTokenType.ARRAY ||
                            lastType == JsonTokenType.OBJECT ||
                            lastType == JsonTokenType.VALUE_SEPARATOR ||
                            lastType == JsonTokenType.NONE
                        ) {
                            COLOR_KEY
                        } else {
                            COLOR_VALUE
                        }
                    val close = indexOfNextUnescapedQuote(pretty, tokenIndex + 1)
                    if (close < tokenIndex) return sb // unterminated string: stop
                    setColor(sb, tokenIndex, close, color)
                    index = close + 1
                }

                JsonTokenType.NONE -> return sb
            }
            lastType = tokenType
        }
        return sb
    }

    private fun setColor(
        sb: SpannableStringBuilder,
        start: Int,
        endInclusive: Int,
        color: Int,
    ) {
        if (endInclusive < start) return
        sb.setSpan(ForegroundColorSpan(color), start, endInclusive, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
    }
}
