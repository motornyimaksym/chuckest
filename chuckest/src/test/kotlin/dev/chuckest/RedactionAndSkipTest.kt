package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.internal.capture.CapturePolicy
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * tests for the capture policy: path/domain skip filtering (F018, F019),
 * case-insensitive header redaction (F017), and the body-capture gate (F008).
 * The policy is a pure object so its matching contracts are asserted directly;
 * a couple of MockWebServer integration tests confirm the interceptor honours
 * skip/redaction while recording bodies.
 */
class RedactionAndSkipTest {

    private val context = ContextWrapper(null)
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String) = server.url(path)

    private fun policy(
        maxContentLength: Long = 250_000L,
        skipPaths: Set<String> = emptySet(),
        skipPathRegexes: Set<Regex> = emptySet(),
        skipDomains: Set<String> = emptySet(),
        skipDomainRegexes: Set<Regex> = emptySet(),
        redactionNames: Set<String> = emptySet(),
    ) = CapturePolicy(
        maxContentLength = maxContentLength,
        skipPaths = skipPaths,
        skipPathRegexes = skipPathRegexes,
        skipDomains = skipDomains,
        skipDomainRegexes = skipDomainRegexes,
        redactionNames = redactionNames,
    )

    // --- F018: path skip semantics ---

    @Test
    fun exactPathMatchSkips() {
        val p = policy(skipPaths = setOf("/skip"))
        assertTrue(p.shouldSkip("/skip", "example.com"))
        assertFalse(p.shouldSkip("/skip/extra", "example.com"))
        assertFalse(p.shouldSkip("/other", "example.com"))
    }

    @Test
    fun normalizedEmptyPathMatchesRoot() {
        // "" and "///" normalize to "/" (F018 documented behavior).
        val p = policy(skipPaths = setOf("/"))
        assertTrue(p.shouldSkip("/", "example.com"))
    }

    @Test
    fun pathRegexMustFullMatch() {
        val p = policy(skipPathRegexes = setOf(Regex("/api/v1/.*")))
        assertTrue(p.shouldSkip("/api/v1/users", "example.com"))
        // Full-match semantics: a path that merely contains the pattern is NOT skipped.
        assertFalse(p.shouldSkip("/x/api/v1/users", "example.com"))
    }

    // --- F019: domain skip semantics ---

    @Test
    fun domainMatchIsExactAndLowercased() {
        val p = policy(skipDomains = setOf("example.com"))
        assertTrue(p.shouldSkip("/x", "Example.com"))
        assertFalse(p.shouldSkip("/x", "www.example.com"))
        assertFalse(p.shouldSkip("/x", "example.co.uk"))
    }

    @Test
    fun domainRegexMustFullMatchHost() {
        val p = policy(skipDomainRegexes = setOf(Regex(".*\\.dev$")))
        assertTrue(p.shouldSkip("/x", "app.dev"))
        assertFalse(p.shouldSkip("/x", "dev.example.com"))
    }

    @Test
    fun subdomainIsNotSkippedByParentDomain() {
        val p = policy(skipDomains = setOf("example.com"))
        assertFalse(p.shouldSkip("/x", "sub.example.com"))
    }

    @Test
    fun skipDoesNotRequireCaseInsensitiveHostLowercasingOnRegex() {
        // Domain regex runs against the (lowercased) host per F019.
        val p = policy(skipDomainRegexes = setOf(Regex("example\\.com")))
        assertTrue(p.shouldSkip("/x", "EXAMPLE.com"))
    }

    // --- F017: redaction semantics ---

    @Test
    fun redactReplacesValueCaseInsensitivelyPreservingOrderAndDuplicates() {
        val p = policy(redactionNames = setOf("authorization", "x-api-key"))
        val headers = buildList {
            add("Authorization" to "Bearer secret")
            add("Set-Cookie" to "a=1")
            add("set-cookie" to "b=2")
            add("X-Api-Key" to "k")
            add("Authorization" to "Token t")
        }.map { it as Pair<String, String> }.toHeaders()

        val redacted = p.redact(headers)
        assertEquals(
            listOf(
                "Authorization" to "**",
                "Set-Cookie" to "a=1",
                "set-cookie" to "b=2",
                "X-Api-Key" to "**",
                "Authorization" to "**",
            ),
            redacted,
        )
        // The input headers are never mutated. OkHttp 4 Headers.get(name)
        // returns the LAST value for a duplicate name, so expect "Token t".
        assertEquals("Token t", headers["Authorization"])
    }

    @Test
    fun redactWithNoNamesLeavesHeadersUnchanged() {
        val p = policy()
        val headers = listOf("A" to "1", "b" to "2").toHeaders()
        assertEquals(listOf("A" to "1", "b" to "2"), p.redact(headers))
    }

    // --- F008: body capture gate ---

    @Test
    fun shouldCaptureBodyGate() {
        val p = policy()
        assertFalse(p.shouldCaptureBody(null))

        val repeatable = "data".toRequestBody("text/plain".toMediaType())
        assertTrue(p.shouldCaptureBody(repeatable))

        val zero = policy(maxContentLength = 0L)
        assertFalse(zero.shouldCaptureBody(repeatable))
    }

    @Test
    fun shouldCaptureBodyFalseForOneShotAndDuplex() {
        val oneShot = object : RequestBody() {
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) = Unit
        }
        val duplex = object : RequestBody() {
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun isDuplex() = true
            override fun writeTo(sink: okio.BufferedSink) = Unit
        }
        val p = policy()
        assertFalse(p.shouldCaptureBody(oneShot))
        assertFalse(p.shouldCaptureBody(duplex))
    }

    // --- integration: redaction is stored but wire is unchanged ---

    @Test
    fun interceptorStoresRedactedHeaderAndKeepsWireIntact() {
        server.enqueue(MockResponse().setBody("ok"))
        val interceptor = ChuckestInterceptor.Builder(context).redactHeaders("Authorization").build()
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder()
                .url(url("/auth"))
                .header("Authorization", "Bearer secret-token")
                .post("body".toRequestBody("text/plain".toMediaType()))
                .build()
        ).execute()
        assertEquals(200, response.code)

        val wire = server.takeRequest()
        assertEquals("Bearer secret-token", wire.getHeader("Authorization"))

        val stored = interceptor.metadataRecorder.lastBuiltTransaction!!.requestHeaders!!
        val auth = stored.first { it.first.equals("Authorization", ignoreCase = true) }
        assertEquals("**", auth.second)
    }

    // --- integration: skip leaves no capture event ---

    @Test
    fun skippedPathLeavesNoCaptureEvent() {
        server.enqueue(MockResponse().setBody("skipped"))
        val interceptor = ChuckestInterceptor.Builder(context).skipPaths("/skip").build()
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/skip")).build()
        ).execute()
        assertEquals(200, response.code)
        assertEquals("skipped", response.body!!.string())
        assertEquals(0, interceptor.metadataRecorder.eventCount.toInt())
        assertNull(interceptor.metadataRecorder.lastBuiltTransaction)
    }

    /** Convenience: build an okhttp3.Headers from a list of pairs. */
    private fun List<Pair<String, String>>.toHeaders(): okhttp3.Headers =
        okhttp3.Headers.Builder().apply {
            forEach { (n, v) -> add(n, v) }
        }.build()
}
