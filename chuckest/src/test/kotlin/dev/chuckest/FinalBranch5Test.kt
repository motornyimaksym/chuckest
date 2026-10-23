package dev.chuckest

import dev.chuckest.internal.capture.ResponseCapture
import dev.chuckest.internal.decoding.ResolvedBody
import dev.chuckest.internal.export.CurlExporter
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.support.FormattedUrl
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Final few branches: identity/type equals, curl compressed flag case
 * variants, GraphQL detection through request building, FormattedUrl
 * host-with-port segments and empty scheme.
 */
class FinalBranch5Test {

    @Test
    fun equalityIdentityAndWrongType() {
        val r = ResponseCapture.Result(byteArrayOf(1), "", false, 1L, false, null)
        assertTrue(r == r)
        assertFalse(r.equals(Any()))

        val b = ResolvedBody(byteArrayOf(1), true, false, false)
        assertTrue(b == b)
        assertFalse(b.equals(Any()))
    }

    @Test
    fun curlCompressedCaseVariants() {
        assertTrue(CurlExporter.toCurl(Transaction(method = "GET", url = "http://x", requestHeaders = listOf("Accept-Encoding" to "GZIP"))).contains("--compressed"))
        assertTrue(CurlExporter.toCurl(Transaction(method = "GET", url = "http://x", requestHeaders = listOf("accept-encoding" to "BR"))).contains("--compressed"))
        assertFalse(CurlExporter.toCurl(Transaction(method = "GET", url = "http://x", requestHeaders = listOf("Accept-Encoding" to "deflate"))).contains("--compressed"))
    }

    @Test
    fun metadataGraphQlThroughRequestBuilding() {
        val request = okhttp3.Request.Builder()
            .url("http://x/graphql")
            .header("Content-Type", "application/json")
            .post(okhttp3.RequestBody.create(
                "application/json".toMediaType(),
                """{"query":"query GetUser { user { id } }"}""",
            ))
            .build()
        val recorder = dev.chuckest.internal.capture.MetadataRecorder(
            collector = dev.chuckest.api.ChuckestCollector(android.content.ContextWrapper(null)),
            redactionNames = { emptySet() },
        )
        val t = recorder.buildRequestTransaction(request)
        assertTrue(t.graphQlDetected)
        // The body is not read at request-metadata time (the body capture pipeline captures body
        // separately), so no operation name is derived from the payload.
        // GraphQL detection here is host/path-based.
        assertEquals(null, t.graphQlOperationName)
        assertTrue(t.url!!.contains("graphql"))
    }

    @Test
    fun formattedUrlEncodedPathEmptySegments() {
        val f = FormattedUrl.from("http://x/", false)!!
        assertEquals("", f.pathWithQuery)
        assertEquals("http://x", f.url)
    }
}
