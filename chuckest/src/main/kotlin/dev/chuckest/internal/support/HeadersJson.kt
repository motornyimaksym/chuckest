package dev.chuckest.internal.support

/**
 * Order-preserving JSON serializer for header name/value pairs (F025).
 *
 * Headers are stored as an array of two-element arrays:
 * `[["Name","value"],["name2","v2"],["Name","other-duplicate"]]`.
 * Names, values, duplicates and order round-trip exactly; there is no
 * map collapse and no external JSON library (no Gson in production).
 *
 * Only standard JSON escapes are produced: `\"`, `\\`, control characters
 * as `\uXXXX`. Decoding rejects malformed input with [IllegalArgumentException]
 * so a corrupted row fails explicitly instead of silently changing headers.
 */
internal object HeadersJson {
    fun encode(headers: List<Pair<String, String>>): String = buildString {
        append('[')
        headers.forEachIndexed { index, (name, value) ->
            if (index > 0) append(',')
            append('[')
            append(encodeString(name))
            append(',')
            append(encodeString(value))
            append(']')
        }
        append(']')
    }

    fun decode(json: String?): List<Pair<String, String>>? {
        if (json == null) return null
        val trimmed = json.trim()
        if (trimmed == "[]") return emptyList()
        if (trimmed.length < 2 || trimmed[0] != '[' || trimmed[trimmed.length - 1] != ']') {
            throw IllegalArgumentException("Not a header array: $json")
        }
        val entries = mutableListOf<Pair<String, String>>()
        var position = 1
        val outer = trimmed
        while (true) {
            position = skipSpaces(outer, position)
            if (outer[position] == ']') return entries
            if (outer[position] != '[') throw IllegalArgumentException("Expected entry at $position in $json")
            position += 1
            position = skipSpaces(outer, position)
            val namePair = readString(outer, position)
            val name = namePair.first
            position = namePair.second
            position = skipSpaces(outer, position)
            if (outer[position] != ',') throw IllegalArgumentException("Expected ',' in $json")
            position += 1
            position = skipSpaces(outer, position)
            val valuePair = readString(outer, position)
            val value = valuePair.first
            position = valuePair.second
            position = skipSpaces(outer, position)
            if (outer[position] != ']') throw IllegalArgumentException("Expected ']' in $json")
            position += 1
            entries += name to value
            position = skipSpaces(outer, position)
            when (val sep = outer[position]) {
                ']' -> return entries
                ',' -> position += 1
                else -> throw IllegalArgumentException("Expected ',' or ']' in $json")
            }
        }
    }

    private fun skipSpaces(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i] == ' ') i++
        return i
    }

    private fun readString(text: String, from: Int): Pair<String, Int> {
        require(text[from] == '"') { "Expected '\"' at $from in $text" }
        val builder = StringBuilder()
        var i = from + 1
        while (true) {
            when (val c = text[i]) {
                '"' -> return builder.toString() to (i + 1)
                '\\' -> {
                    when (val esc = text[i + 1]) {
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '/' -> builder.append('/')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000C')
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'u' -> {
                            builder.append(
                                text.substring(i + 2, i + 6).toInt(16).toChar()
                            )
                            i += 4
                        }
                        else -> throw IllegalArgumentException("Bad escape \\$esc in $text")
                    }
                    i += 2
                }
                else -> {
                    if (c.code < 0x20) throw IllegalArgumentException("Raw control char in $text")
                    builder.append(c)
                    i += 1
                }
            }
        }
    }

    private fun encodeString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) {
                    append("\\u" + Integer.toHexString(c.code).padStart(4, '0'))
                } else {
                    append(c)
                }
            }
        }
        append('"')
    }
}
