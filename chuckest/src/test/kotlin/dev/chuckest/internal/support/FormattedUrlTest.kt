package dev.chuckest.internal.support

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the F037 URL display formatter (T-F037: percent escapes,
 * plus signs, Unicode, repeated query keys, encoded slash, default-port
 * hiding, toggle visibility only when the forms differ).
 *
 * The store keeps the decoded display URL (see [toDisplayUrl]); [FormattedUrl]
 * re-derives both display forms from that stored value. The
 * stored source and the network URL are never rewritten.
 */
class FormattedUrlTest {

    // ------------------------------------------------------------------
    // Toggle visibility: forms must differ for the toggle to appear
    // ------------------------------------------------------------------

    @Test
    fun plainUrlHasIdenticalFormsAndNoToggle() {
        val url = "http://example.com/api/orders?x=1&y=2"
        assertFalse(FormattedUrl.doesUrlRequireEncoding(url))
        assertEquals(
            FormattedUrl.from(url, encoded = false)!!.url,
            FormattedUrl.from(url, encoded = true)!!.url,
        )
    }

    @Test
    fun unparseableUrlHasNoFormsAndNoToggle() {
        assertNull(FormattedUrl.from(null, encoded = false))
        assertNull(FormattedUrl.from("", encoded = true))
        assertNull(FormattedUrl.from("not a url", encoded = false))
        assertFalse(FormattedUrl.doesUrlRequireEncoding(null))
        assertFalse(FormattedUrl.doesUrlRequireEncoding("not a url"))
    }

    // ------------------------------------------------------------------
    // Unicode / percent escapes
    // ------------------------------------------------------------------

    @Test
    fun unicodePathIsReencodedForEncodedForm() {
        // Stored (decoded) URL; encoded form must percent-escape UTF-8.
        val stored = "http://example.com/путь"
        val decoded = FormattedUrl.from(stored, encoded = false)
        val encoded = FormattedUrl.from(stored, encoded = true)
        assertEquals("http://example.com/путь", decoded!!.url)
        assertEquals("http://example.com/%D0%BF%D1%83%D1%82%D1%8C", encoded!!.url)
        assertTrue(FormattedUrl.doesUrlRequireEncoding(stored))
    }

    @Test
    fun unicodeQueryValueIsReencodedForEncodedForm() {
        val stored = "http://example.com/search?name=Пашук"
        val encoded = FormattedUrl.from(stored, encoded = true)
        assertEquals(
            "http://example.com/search?name=%D0%9F%D0%B0%D1%88%D1%83%D0%BA",
            encoded!!.url,
        )
        assertEquals("name=Пашук", FormattedUrl.from(stored, encoded = false)!!.queryForm())
    }

    private fun FormattedUrl.queryForm(): String {
        val idx = pathWithQuery.indexOf('?')
        return if (idx >= 0) pathWithQuery.substring(idx + 1) else ""
    }

    @Test
    fun percentEncodedSpaceRoundTripsToRawSpaceInDecodedForm() {
        val stored = "http://example.com/q?q=a b"
        val decoded = FormattedUrl.from(stored, encoded = false)
        val encoded = FormattedUrl.from(stored, encoded = true)
        assertEquals("http://example.com/q?q=a b", decoded!!.url)
        assertEquals("http://example.com/q?q=a%20b", encoded!!.url)
    }

    // ------------------------------------------------------------------
    // Query semantics (T-F037 fixtures)
    // ------------------------------------------------------------------

    @Test
    fun plusInQueryIsSpaceInDecodedFormAndLiteralInEncodedForm() {
        // OkHttp decodes '+' in a query as a space in [HttpUrl.query] and
        // keeps it literal in [HttpUrl.encodedQuery] (upstream parity): the
        // toggle is visible and the two forms differ exactly at the plus.
        val stored = "http://example.com/search?q=hello+world"
        val decoded = FormattedUrl.from(stored, encoded = false)
        val encoded = FormattedUrl.from(stored, encoded = true)
        assertEquals("http://example.com/search?q=hello world", decoded!!.url)
        assertEquals("http://example.com/search?q=hello+world", encoded!!.url)
        assertTrue(FormattedUrl.doesUrlRequireEncoding(stored))
    }

    @Test
    fun repeatedQueryKeysArePreservedInBothForms() {
        val stored = "http://example.com/q?tag=a&tag=b&tag=c"
        val decoded = FormattedUrl.from(stored, encoded = false)
        val encoded = FormattedUrl.from(stored, encoded = true)
        for (value in listOf("tag=a", "tag=b", "tag=c")) {
            assertTrue("decoded keeps $value", decoded!!.pathWithQuery.contains(value))
            assertTrue("encoded keeps $value", encoded!!.pathWithQuery.contains(value))
        }
        assertEquals(decoded!!.pathWithQuery, encoded!!.pathWithQuery)
    }

    @Test
    fun encodedSlashRoundTripsThroughParse() {
        // An already-encoded URL: '%2F' in the path is a literal slash
        // character inside one segment, not a path separator.
        val encodedUrl = "http://example.com/a%2Fb"
        val encoded = FormattedUrl.from(encodedUrl, encoded = true)
        val decoded = FormattedUrl.from(encodedUrl, encoded = false)
        assertEquals("http://example.com/a%2Fb", encoded!!.url)
        assertEquals("http://example.com/a/b", decoded!!.url)
        assertTrue(FormattedUrl.doesUrlRequireEncoding(encodedUrl))
    }

    @Test
    fun queryOrderAndValuesAreNotNormalized() {
        val stored = "http://example.com/q?b=2&a=1"
        val decoded = FormattedUrl.from(stored, encoded = false)
        assertTrue("query order preserved", decoded!!.pathWithQuery.contains("b=2&a=1"))
    }

    // ------------------------------------------------------------------
    // Ports and path shape (upstream FormattedUrl parity)
    // ------------------------------------------------------------------

    @Test
    fun defaultPortsAreHiddenInBothForms() {
        assertEquals(
            "http://example.com/x",
            FormattedUrl.from("http://example.com:80/x", encoded = false)!!.url,
        )
        assertEquals(
            "https://example.com/x",
            FormattedUrl.from("https://example.com:443/x", encoded = true)!!.url,
        )
    }

    @Test
    fun nonDefaultPortsAreKept() {
        assertEquals(
            "http://example.com:8080/x",
            FormattedUrl.from("http://example.com:8080/x", encoded = false)!!.url,
        )
        assertEquals(
            "https://example.com:8443/x",
            FormattedUrl.from("https://example.com:8443/x", encoded = true)!!.url,
        )
    }

    @Test
    fun pathWithQueryExcludesSchemeAndAuthority() {
        val formatted = FormattedUrl.from("http://example.com/a/b?x=1", encoded = false)
        assertEquals("/a/b?x=1", formatted!!.pathWithQuery)
    }

    @Test
    fun rootUrlHasEmptyPathWithQuery() {
        val formatted = FormattedUrl.from("http://example.com", encoded = false)
        assertEquals("", formatted!!.pathWithQuery)
        assertEquals("http://example.com", formatted.url)
    }
}
