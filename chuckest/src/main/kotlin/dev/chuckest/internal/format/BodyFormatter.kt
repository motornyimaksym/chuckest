package dev.chuckest.internal.format

import dev.chuckest.internal.support.DisplayLineChunker
import java.net.URLDecoder
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter

/**
 * Display-only body formatting for the inspector (F038, F039, F043).
 *
 * Contract:
 * - [format] is a pure function: it returns a NEW string for display and never
 * mutates the input. The captured raw bytes/text are stored separately and
 * are the export/copy source of truth, so formatting can never corrupt the
 * raw copy (F038).
 * - Formatters run only when the caller passes [decoded] = true and a
 * matching Content-Type; an encoded/binary body or a body whose
 * Content-Type is unknown is returned unchanged (no guessing from the
 * body's leading bytes).
 * - Every formatter fails safe: malformed input is returned verbatim (raw
 * fallback) instead of throwing or inventing content.
 * - JSON pretty-printing is a strict streaming tokenizer: number literals are
 * copied verbatim (never parsed to Double, so large integer IDs survive),
 * string tokens are copied verbatim (escapes/` \uXXXX `/Unicode preserved),
 * duplicate keys are preserved. A depth limit and an output-size limit
 * bound the work (F024); beyond either, the raw text is returned.
 * - XML formatting uses only platform APIs with secure processing, no entity
 * expansion and (where the platform supports it) DOCTYPE forbidden, so XML
 * parsing never reaches the network, a file or an external entity (F039).
 * - [toDisplayLines] implements the F043 presentation chunking: long body
 * lines are displayed in parts of at most [CHUNK_THRESHOLD] characters,
 * never splitting a surrogate pair.
 */
internal object BodyFormatter {

    /** Upstream chunk threshold for long display lines (F043). */
    const val CHUNK_THRESHOLD: Int = 500

    /** Max nesting depth before the JSON pretty-printer falls back to raw. */
    const val MAX_JSON_DEPTH: Int = 512

    /** Max formatted length before the output is discarded in favor of raw. */
    const val MAX_FORMATTED_OUTPUT: Int = 1_000_000

    // ------------------------------------------------------------------
    // Dispatcher (content-type driven, decode-state aware)
    // ------------------------------------------------------------------

    /**
     * Returns display text for [body] given its [contentType].
     *
     * @param body decoded captured body text (null/empty for absent bodies)
     * @param contentType raw `Content-Type` header value (may be null)
     * @param decoded whether the body was actually decoded to text
     * (false means binary/encoded capture: never format it)
     */
    fun format(body: String?, contentType: String?, decoded: Boolean = true): String {
        if (body.isNullOrEmpty()) return body ?: ""
        if (!decoded) return body
        return when (mediaType(contentType)) {
            "json" -> formatJson(body)
            "xml" -> formatXml(body)
            "form" -> formatUrlEncodedForm(body)
            else -> body
        }
    }

    /**
     * Classifies a raw Content-Type into a formatter family.
     *
     * @return "json" | "xml" | "form" | "other". Never guesses from body
     * content: without a Content-Type the body is left as plain text.
     */
    fun mediaType(contentType: String?): String {
        val mt = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
            ?: return "other"
        val subtype = mt.substringAfter('/', missingDelimiterValue = "").trim()
        return when {
            subtype == "json" || subtype.endsWith("+json") -> "json"
            subtype == "xml" || subtype.endsWith("+xml") -> "xml"
            mt == "application/x-www-form-urlencoded" -> "form"
            else -> "other"
        }
    }

    // ------------------------------------------------------------------
    // JSON pretty-print (strict tokenizer, no Gson)
    // ------------------------------------------------------------------

    /**
     * Pretty-prints [body] with 2-space indentation. Numbers are copied
     * verbatim (no Double conversion), strings verbatim (escapes preserved),
     * duplicate keys preserved. Returns [body] unchanged when it is not
     * valid JSON or exceeds the depth/output limits.
     */
    fun formatJson(body: String): String {
        if (body.isEmpty()) return body
        val parser = JsonPrettyParser(body)
        val pretty = try {
            parser.parseValue(depth = 0)
        } catch (e: JsonFormatException) {
            return body
        }
        try {
            parser.skipWhitespace()
        } catch (e: JsonFormatException) {
            return body
        }
        if (!parser.atEnd()) return body // trailing data -> malformed
        if (pretty.length > MAX_FORMATTED_OUTPUT) return body
        return pretty
    }

    private class JsonPrettyParser(private val s: String) {
        private var i = 0

        fun atEnd() = i >= s.length

        fun skipWhitespace() {
            while (i < s.length) {
                val c = s[i]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++ else break
            }
        }

        private fun peek(): Char {
            if (i >= s.length) throw JsonFormatException("unexpected end")
            return s[i]
        }

        fun parseValue(depth: Int): String {
            skipWhitespace()
            if (i >= s.length) throw JsonFormatException("unexpected end")
            return when (val c = s[i]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseStringToken()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                else -> parseNumberToken()
            }
        }

        private fun literal(word: String): String {
            if (!s.startsWith(word, i)) throw JsonFormatException("bad literal at $i")
            i += word.length
            return word
        }

        private fun parseObject(depth: Int): String {
            if (depth >= MAX_JSON_DEPTH) throw JsonFormatException("depth limit")
            i++ // '{'
            skipWhitespace()
            if (i < s.length && s[i] == '}') {
                i++
                return "{}"
            }
            val innerIndent = INDENT.repeat(depth + 1)
            val closeIndent = INDENT.repeat(depth)
            val sb = StringBuilder("{\n")
            while (true) {
                skipWhitespace()
                if (i >= s.length || s[i] != '"') throw JsonFormatException("expected key")
                val key = parseStringToken()
                skipWhitespace()
                if (i >= s.length || s[i] != ':') throw JsonFormatException("expected : after key")
                i++
                sb.append(innerIndent).append(key).append(": ")
                sb.append(parseValue(depth + 1))
                skipWhitespace()
                if (i >= s.length) throw JsonFormatException("unexpected end in object")
                when (s[i]) {
                    ',' -> { i++; sb.append(',').append('\n') }
                    '}' -> { i++; sb.append('\n').append(closeIndent).append("}"); return sb.toString() }
                    else -> throw JsonFormatException("expected , or }")
                }
            }
        }

        private fun parseArray(depth: Int): String {
            if (depth >= MAX_JSON_DEPTH) throw JsonFormatException("depth limit")
            i++ // '['
            skipWhitespace()
            if (i < s.length && s[i] == ']') {
                i++
                return "[]"
            }
            val innerIndent = INDENT.repeat(depth + 1)
            val closeIndent = INDENT.repeat(depth)
            val sb = StringBuilder("[\n")
            while (true) {
                sb.append(innerIndent)
                sb.append(parseValue(depth + 1))
                skipWhitespace()
                if (i >= s.length) throw JsonFormatException("unexpected end in array")
                when (s[i]) {
                    ',' -> { i++; sb.append(',').append('\n') }
                    ']' -> { i++; sb.append('\n').append(closeIndent).append("]"); return sb.toString() }
                    else -> throw JsonFormatException("expected , or ]")
                }
            }
        }

        /** Returns the string token VERBATIM (quotes and escapes included). */
        private fun parseStringToken(): String {
            val start = i
            i++ // opening quote
            while (true) {
                if (i >= s.length) throw JsonFormatException("unterminated string")
                val c = s[i]
                when {
                    c == '\\' -> {
                        if (i + 1 >= s.length) throw JsonFormatException("dangling escape")
                        val esc = s[i + 1]
                        if (esc != '"' && esc != '\\' && esc != '/' && esc != 'b' &&
                            esc != 'f' && esc != 'n' && esc != 'r' && esc != 't' && esc != 'u'
                        ) {
                            throw JsonFormatException("bad escape \\$esc")
                        }
                        if (esc == 'u') {
                            for (k in 0 until 4) {
                                val p = i + 2 + k
                                if (p >= s.length || !s[p].isHexDigit()) {
                                    throw JsonFormatException("bad \\u escape")
                                }
                            }
                            i += 6
                        } else {
                            i += 2
                        }
                    }
                    c == '"' -> { i++; return s.substring(start, i) }
                    c < ' ' -> throw JsonFormatException("control char in string")
                    else -> i++
                }
            }
        }

        /** Returns the number token VERBATIM (literal preserved, no Double). */
        private fun parseNumberToken(): String {
            val start = i
            if (s[i] == '-') i++
            // integer part
            if (i >= s.length) throw JsonFormatException("bad number")
            if (s[i] == '0') {
                i++
            } else if (s[i] in '1'..'9') {
                while (i < s.length && s[i] in '0'..'9') i++
            } else {
                throw JsonFormatException("bad number at $start")
            }
            // fraction
            if (i < s.length && s[i] == '.') {
                i++
                if (i >= s.length || s[i] !in '0'..'9') throw JsonFormatException("bad fraction")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            // exponent
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') throw JsonFormatException("bad exponent")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            return s.substring(start, i)
        }
    }

    private class JsonFormatException(message: String) : Exception(message)

    private const val INDENT = "  "

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    // ------------------------------------------------------------------
    // XML pretty-print (platform APIs, secure, no external entities)
    // ------------------------------------------------------------------

    /**
     * Indents [body] with 2 spaces using the platform JAXP stack.
     *
     * Security (F039): secure processing on, entity references NOT expanded,
     * and DOCTYPE declarations disallowed where the platform supports the
     * feature — so parsing never resolves external entities, network or file
     * sources. Any parse/transform failure returns [body] verbatim.
     */
    fun formatXml(body: String): String {
        if (body.isBlank()) return body
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isExpandEntityReferences = false
            try {
                factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            } catch (_: Exception) {
                // platform without the feature: still safe enough for display
            }
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Exception) {
                // platform without the feature: DOCTYPE tolerated, entities still not expanded
            }
            val document = factory.newDocumentBuilder()
                .parse(InputSource(StringReader(body)))
            val writer = StringWriter()
            TransformerFactory.newInstance()
                .also { tf ->
                    try {
                        tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                    } catch (_: Exception) {
                    }
                }
                .newTransformer()
                .apply {
                    setOutputProperty(OutputKeys.INDENT, "yes")
                    setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2")
                }
                .transform(DOMSource(document), StreamResult(writer))
            writer.toString()
        } catch (e: Exception) {
            body
        }
    }

    // ------------------------------------------------------------------
    // application/x-www-form-urlencoded
    // ------------------------------------------------------------------

    /**
     * Formats a form-urlencoded body as `key: value` lines.
     *
     * Correct edge handling (F039, T-F039):
     * - `=` inside a value is preserved (split on the FIRST `=` only);
     * - `+` decodes to a space, `%XX` percent escapes are decoded as UTF-8;
     * - repeated keys keep every occurrence in order;
     * - an entry without `=` gets an empty value;
     * - a bad percent escape (e.g. `%zz` or a trailing `%`) returns [form]
     * verbatim instead of throwing.
     */
    fun formatUrlEncodedForm(form: String): String {
        if (form.isBlank()) return form
        return try {
            form.split("&").joinToString(separator = "\n") { entry ->
                val eq = entry.indexOf('=')
                val key = if (eq >= 0) urlDecode(entry.substring(0, eq)) else urlDecode(entry)
                val value = if (eq >= 0) urlDecode(entry.substring(eq + 1)) else ""
                "$key: $value"
            }
        } catch (e: Exception) {
            form
        }
    }

    /**
     * Percent-decode as UTF-8; `+` becomes a space. Throws on bad escapes.
     * Uses the String-charset overload because URLDecoder.decode(String,
     * Charset) only exists from Android API 33+ (minSdk here is 21).
     */
    private fun urlDecode(s: String): String {
        @Suppress("DEPRECATION")
        return URLDecoder.decode(s, "UTF-8")
    }

    // ------------------------------------------------------------------
    // F043 presentation chunking
    // ------------------------------------------------------------------

    /**
     * Splits [text] into display lines of at most [CHUNK_THRESHOLD]
     * characters (F043). Real newlines end a line; a line longer than the
     * threshold is cut into parts. A cut never splits a surrogate pair
     * (the cut moves back one code unit when it would). The concatenation of
     * the returned lines (LF-joined) reproduces the input for LF-only text;
     * no bytes/characters are lost, so copy/search across chunk boundaries
     * still works.
     */
    fun toDisplayLines(text: String): List<String> =
        DisplayLineChunker.lineRanges(text, CHUNK_THRESHOLD)
            .map { line -> text.substring(line.start, line.end) }
}
