package dev.chuckest.internal.support

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JVM tests for the header JSON serializer (F025): order, duplicates,
 * escaping round-trips and malformed-input behavior.
 */
class HeadersJsonTest {

    @Test
    fun emptyListRoundTrips() {
        val encoded = HeadersJson.encode(emptyList())
        assertEquals("[]", encoded)
        assertEquals(emptyList<Pair<String, String>>(), HeadersJson.decode(encoded))
    }

    @Test
    fun nullRoundTripsAsNull() {
        assertNull(HeadersJson.decode(null))
    }

    @Test
    fun orderAndDuplicatesRoundTripExactly() {
        val headers = listOf(
            "Set-Cookie" to "a=1",
            "Set-Cookie" to "b=2",
            "SET-COOKIE" to "c=3",
            "X-Once" to "1",
        )
        val decoded = HeadersJson.decode(HeadersJson.encode(headers))
        assertEquals(headers, decoded)
    }

    @Test
    fun escapingRoundTripsQuotesBackslashesNewlinesAndControlCharacters() {
        val headers = listOf(
            "Name" to "value with \"quotes\" and \\backslash\\",
            "Newline" to "line1\nline2\r\nend",
            "Tab" to "a\tb",
            "Control" to "a\u0001b",
            "Backslash" to "C:\\path\\to\\file",
            "UppercaseEscape" to "f\u000C",
            "Unicode" to "ключ значення 日本語",
            "Empty" to "",
        )
        val encoded = HeadersJson.encode(headers)
        val decoded = HeadersJson.decode(encoded)
        assertEquals(headers, decoded)
        // The encoded form must be a valid flat JSON array of pairs.
        assertTrue(encoded.startsWith("[[") && encoded.endsWith("]]"))
        assertTrue(encoded.contains("\\\""))
        assertTrue(encoded.contains("\\n"))
        assertTrue(encoded.contains("\\u0001"))
    }

    @Test
    fun decodeRejectsMalformedInput() {
        val malformed = listOf(
            "",
            "[",
            "['a','b']",
            "[\"a\",\"b\"]",
            "[\"a\" [\"b\"]]",
            "[\"a\",\"b\"  \"c\",\"d\"]",
            "[\"a\",\"\\x\"]",
            "[\"a\",\"bad escape \\z\"]",
            "[\"a\",\"raw control \u0001\"]",
            "[\"a\"]",
        )
        malformed.forEach { input ->
            try {
                HeadersJson.decode(input)
                fail("expected failure for: $input")
            } catch (expected: IllegalArgumentException) {
                // documented malformed input
            }
        }
    }

    @Test
    fun decodeRoundTripsThroughEncodedFormForArbitraryHeaders() {
        val random = listOf(
            "X-One" to "1",
            "X-Two" to "two",
            "X-Three" to "3 with \"specials\" \\ \n \t \u0000",
            "x-two" to "TWO",
        )
        val first = HeadersJson.decode(HeadersJson.encode(random))
        val second = HeadersJson.decode(HeadersJson.encode(first!!))
        assertEquals(random, first)
        assertEquals(first, second)
    }
}
