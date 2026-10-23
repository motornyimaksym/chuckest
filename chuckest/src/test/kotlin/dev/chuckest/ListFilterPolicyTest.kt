package dev.chuckest

import dev.chuckest.internal.ui.ListFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * unit tests for the list search policy (F033).
 *
 * The policy mirrors the pinned upstream MainViewModel: blank query shows
 * everything, a digits-only query is a responseCode prefix, any other text
 * is a path/GraphQL-operation substring. Pure JVM, no Android types.
 */
class ListFilterPolicyTest {

    @Test
    fun blankAndWhitespaceQueriesMatchEverything() {
        for (query in listOf("", " ", "   ", "\t")) {
            val filter = ListFilter.parse(query)
            assertEquals(ListFilter.Kind.NONE, filter.kind)
            assertTrue(filter.isBlank)
            assertNull(filter.codePrefix)
            assertNull(filter.textQuery)
        }
    }

    @Test
    fun digitsOnlyQueriesAreCodePrefixes() {
        // The test corpus (F033): each value must be distinguishable.
        assertCode("2", "2")
        assertCode("20", "20")
        assertCode("200", "200")
        assertCode("404", "404")
        assertCode("0", "0")
        assertCode("9", "9")
        // Longer digit runs stay a code prefix (they simply match nothing
        // unless a code starts with the same digits).
        assertCode("12345", "12345")
        // Leading zeros are preserved: "007" is not the same prefix as "7".
        assertCode("007", "007")
    }

    @Test
    fun nonDigitQueriesAreTextSubstrings() {
        for (query in listOf("users", "GET", "/api", "404 page", "4x", "%", "_", "Ünïcode", "a-b_c")) {
            val filter = ListFilter.parse(query)
            assertEquals(ListFilter.Kind.TEXT, filter.kind)
            assertNull(filter.codePrefix)
            assertEquals(query, filter.textQuery)
        }
    }

    @Test
    fun mixedDigitLetterQueriesAreText() {
        for (query in listOf("2x", "x2", "200abc", " 2", "2 ")) {
            val filter = ListFilter.parse(query)
            assertEquals(ListFilter.Kind.TEXT, filter.kind)
            assertEquals(query, filter.textQuery)
        }
    }

    private fun assertCode(input: String, prefix: String) {
        val filter = ListFilter.parse(input)
        assertEquals(ListFilter.Kind.CODE, filter.kind)
        assertEquals(prefix, filter.codePrefix)
        assertNull(filter.textQuery)
        assertFalse(filter.isBlank)
    }
}
