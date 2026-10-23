package dev.chuckest

import dev.chuckest.internal.support.HeadersJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Edge/branch coverage for [HeadersJson] : malformed inputs, control
 * characters, escapes, whitespace, empty arrays, and explicit failures.
 */
class HeadersJsonEdgeTest {

    @Test
    fun nullDecodesToNullAndEmptyArrayToEmptyList() {
        assertNull(HeadersJson.decode(null))
        assertEquals(emptyList<Pair<String, String>>(), HeadersJson.decode("[]"))
        assertEquals(emptyList<Pair<String, String>>(), HeadersJson.decode("  [ ]  "))
    }

    @Test
    fun whitespaceBetweenEntriesIsTolerated() {
        assertEquals(
            listOf("a" to "1", "b" to "2"),
            HeadersJson.decode("""[["a", "1"], ["b","2"]]"""),
        )
    }

    @Test
    fun allStandardEscapesDecode() {
        val json = """[["n","\"\\/\b\f\n\r\t\u0041"]]"""
        assertEquals(
            listOf("n" to "\"\\/\b\u000C\n\r\tA"),
            HeadersJson.decode(json),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun malformedOuterJsonThrows() {
        HeadersJson.decode("not-json")
    }

    @Test(expected = IllegalArgumentException::class)
    fun truncatedJsonThrows() {
        HeadersJson.decode("""[["a","1"""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun missingCommaThrows() {
        HeadersJson.decode("""[["a" "1"]]""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun badEscapeThrows() {
        HeadersJson.decode("""[["a","\q"]]""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rawControlCharThrows() {
        HeadersJson.decode("""[["a","\u0001"]]""".replace("\\u0001", "\u0001"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unterminatedStringThrows() {
        HeadersJson.decode("""[["a","1""")
    }

    @Test
    fun encodeEscapesControlAndSpecialChars() {
        val encoded = HeadersJson.encode(listOf("h" to "a\"b\\c\nd\u0001"))
        assertEquals("""[["h","a\"b\\c\nd\u0001"]]""", encoded)
    }
}
