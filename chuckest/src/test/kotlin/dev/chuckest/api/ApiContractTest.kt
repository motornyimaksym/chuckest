package dev.chuckest.api

import android.content.Context
import dev.chuckest.internal.support.HeaderRedaction
import dev.chuckest.internal.support.SkipRules
import java.io.ByteArrayInputStream
import java.io.IOException
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.ByteString
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * PI contract tests: safe defaults, builder validation, decoder
 * contracts, skip/redaction semantics, pass-through behavior and the
 * documented no-result export state.
 *
 * Android is available only as JVM stubs (constructor plumbing); platform
 * behavior (storage, notifications, UI) is verified on devices in later phases.
 */
class ApiContractTest {

    // Concrete Context for JVM unit tests: the PI only stores the
    // reference and never calls platform methods during construction.
    private val context: Context = android.content.ContextWrapper(null)

    private class FakeChain(private val request: Request, private val response: Response) :
        Interceptor.Chain {
        var proceedCount = 0
        var seenRequest: Request? = null

        override fun proceed(request: Request): Response {
            proceedCount++
            seenRequest = request
            return response
        }

        override fun request(): Request = request
        override fun connection(): okhttp3.Connection? = null
        override fun call(): Call = throw UnsupportedOperationException("not used by the interceptor")
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit): Interceptor.Chain = this
    }

    private fun fixedResponse(): Response =
        Response.Builder()
            .request(Request.Builder().url("https://example.invalid/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .build()

    // --- Defaults (F001) ---

    @Test
    fun defaultInterceptorExposesDocumentedSafeDefaults() {
        val interceptor = ChuckestInterceptor(context)
        val config = interceptor.config
        assertEquals(250_000L, config.maxContentLength)
        assertEquals(ChuckestInterceptor.DEFAULT_MAX_CONTENT_LENGTH, config.maxContentLength)
        assertFalse(config.alwaysReadResponseBody)
        assertTrue(config.createShortcut)
        assertNull(config.collector)
        assertTrue(config.redactionNames.isEmpty())
        assertTrue(config.bodyDecoders.isEmpty())
        assertTrue(config.contentEncodingDecoders.isEmpty())
        assertTrue(config.skipPaths.isEmpty())
        assertTrue(config.skipPathRegexes.isEmpty())
        assertTrue(config.skipDomains.isEmpty())
        assertTrue(config.skipDomainRegexes.isEmpty())
    }

    @Test
    fun builderCombinationStoresConfiguration() {
        val collector = ChuckestCollector(context, false, RetentionManager.Period.ONE_DAY)
        val textDecoder = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? = "req"
            override fun decodeResponse(response: Response, body: ByteString): String? = null
        }
        val binaryDecoder = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? = null
            override fun decodeResponse(response: Response, body: ByteString): String? = "bin"
        }
        val identity = object : ContentEncodingDecoder {
            override val encoding = "identity"
            override fun decode(capturedInput: java.io.InputStream) = capturedInput
        }
        val interceptor = ChuckestInterceptor.Builder(context)
            .collector(collector)
            .maxContentLength(1024)
            .redactHeaders(listOf("X-Api-Key"))
            .redactHeaders("Authorization")
            .alwaysReadResponseBody(true)
            .addBodyDecoder(textDecoder)
            .addBodyDecoder(binaryDecoder)
            .addContentEncodingDecoder(identity)
            .skipPaths("/health", "///")
            .skipPaths(Regex("/assets/.*"))
            .skipDomains("Example.Com", "cdn.Example.com")
            .skipDomains(Regex(".*\\.internal\\.invalid"))
            .createShortcut(false)
            .build()

        val config = interceptor.config
        assertSame(collector, config.collector)
        assertEquals(1024L, config.maxContentLength)
        assertTrue(config.alwaysReadResponseBody)
        assertFalse(config.createShortcut)
        assertTrue(config.redactionNames.contains("X-Api-Key"))
        assertTrue(config.redactionNames.contains("Authorization"))
        assertEquals(listOf(textDecoder, binaryDecoder), config.bodyDecoders)
        assertEquals(listOf(identity), config.contentEncodingDecoders)
        assertTrue(config.skipPaths.contains("/health"))
        assertTrue(config.skipPaths.contains("/"))
        assertTrue(config.skipPathRegexes.single().matches("/assets/logo.png"))
        assertTrue(config.skipDomains.contains("example.com"))
        assertTrue(config.skipDomains.contains("cdn.example.com"))
        assertTrue(config.skipDomainRegexes.single().matches("api.internal.invalid"))
    }

    // --- Validation (F001) ---

    @Test
    fun negativeMaxContentLengthIsRejected() {
        val error = runCatching { ChuckestInterceptor.Builder(context).maxContentLength(-1) }
            .exceptionOrNull()
        assertTrue("expected IllegalArgumentException, was $error", error is IllegalArgumentException)
    }

    @Test
    fun zeroMaxContentLengthIsAcceptedAsMetadataOnlyMode() {
        val interceptor = ChuckestInterceptor.Builder(context).maxContentLength(0).build()
        assertEquals(0L, interceptor.config.maxContentLength)
    }

    // --- Skip path/domain semantics (F018, F019) ---

    @Test
    fun pathNormalizationCollapsesBlankSegments() {
        assertEquals("/", SkipRules.normalizePath(""))
        assertEquals("/", SkipRules.normalizePath("///"))
        assertEquals("/a/b", SkipRules.normalizePath("a//b"))
        assertEquals("/x", SkipRules.normalizePath("x/"))
    }

    @Test
    fun skipMatchesExactPathAndFullRegexOnly() {
        val regexes = setOf(Regex("/img/.*\\.png"))
        val domains = setOf("example.invalid")
        assertTrue(
            SkipRules.shouldSkip("/health", "example.invalid", setOf("/health"), regexes, domains, emptySet())
        )
        // Full match: the regex matches the whole encoded path.
        assertTrue(
            SkipRules.shouldSkip("/img/cat.png", "example.invalid", emptySet(), regexes, domains, emptySet())
        )
        // Substring must not skip: the regex is not a full match for "/img/cat.png/x".
        // Domains are excluded here so the assertion isolates regex behavior.
        assertFalse(
            SkipRules.shouldSkip("/img/cat.png/x", "example.invalid", emptySet(), regexes, emptySet(), emptySet())
        )
        // A path hit short-circuits the decision.
        assertTrue(
            SkipRules.shouldSkip("/health", "sub.other.invalid", setOf("/health"), emptySet(), emptySet(), emptySet())
        )
    }

    @Test
    fun skipDomainIsExactAndLowercaseSubdomainsAreNotSkipped() {
        val domains = setOf("example.com")
        val domainRegexes = setOf(Regex(".*\\.dev$"))
        assertTrue(
            SkipRules.shouldSkip("/", "example.com", emptySet(), emptySet(), domains, domainRegexes)
        )
        assertFalse(
            SkipRules.shouldSkip("/", "sub.example.com", emptySet(), emptySet(), domains, domainRegexes)
        )
        assertTrue(
            SkipRules.shouldSkip("/", "app.dev", emptySet(), emptySet(), emptySet(), domainRegexes)
        )
        assertFalse(
            SkipRules.shouldSkip("/", "app.dev.example", emptySet(), emptySet(), emptySet(), domainRegexes)
        )
    }

    // --- Redaction semantics (F017) ---

    @Test
    fun redactionIsCaseInsensitiveAndPreservesOrderAndDuplicates() {
        val headers = okhttp3.Headers.Builder()
            .add("Content-Type", "application/json")
            .add("X-Api-Key", "canary-1")
            .add("x-api-key", "canary-2")
            .add("Authorization", "Bearer canary-3")
            .build()

        val redacted = HeaderRedaction.redact(headers, setOf("x-API-key", "AUTHORIZATION"))

        assertEquals(4, redacted.size)
        assertEquals("application/json", redacted.value(0))
        assertEquals(HeaderRedaction.REDACTED_VALUE, redacted.value(1))
        assertEquals(HeaderRedaction.REDACTED_VALUE, redacted.value(2))
        assertEquals(HeaderRedaction.REDACTED_VALUE, redacted.value(3))
        // Original headers are untouched.
        assertEquals("canary-1", headers.value(1))
    }

    @Test
    fun redactionWithEmptyNameSetReturnsSameInstance() {
        val headers = okhttp3.Headers.headersOf("A", "1")
        val result = HeaderRedaction.redact(headers, emptySet())
        assertSame(headers, result)
    }

    @Test
    fun runtimeRedactHeaderExtendsEffectiveRedactionSet() {
        val interceptor = ChuckestInterceptor(context)
        interceptor.redactHeader("X-Token")
        assertTrue(interceptor.effectiveRedactionNames.contains("X-Token"))
        val headers = okhttp3.Headers.headersOf("x-token", "secret", "Keep", "me")
        val redacted = HeaderRedaction.redact(headers, interceptor.effectiveRedactionNames)
        assertEquals("**", redacted.value(0))
        assertEquals("me", redacted.value(1))
    }

    // --- Decoder contracts (F015, F016) ---

    @Test
    fun bodyDecoderContractReturnsStringOrNull() {
        val decoder = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? = "decoded"
            override fun decodeResponse(response: Response, body: ByteString): String? = null
        }
        val request = Request.Builder().url("https://example.invalid/payload").build()
        assertEquals("decoded", decoder.decodeRequest(request, ByteString.EMPTY))
        val response = fixedResponse()
        assertNull(decoder.decodeResponse(response, ByteString.EMPTY))
    }

    @Test
    fun bodyDecoderMayThrowIOExceptionAsFallbackSignal() {
        val decoder = object : BodyDecoder {
            override fun decodeRequest(request: Request, body: ByteString): String? =
                throw IOException("unsupported shape")
            override fun decodeResponse(response: Response, body: ByteString): String? = null
        }
        val request = Request.Builder().url("https://example.invalid/payload").build()
        try {
            decoder.decodeRequest(request, ByteString.EMPTY)
            fail("expected IOException")
        } catch (expected: IOException) {
            // IOException is the documented fall-through signal.
        }
    }

    @Test
    fun contentEncodingDecoderWrapsCapturedStream() {
        val decoder = object : ContentEncodingDecoder {
            override val encoding = "identity"
            override fun decode(capturedInput: java.io.InputStream): java.io.InputStream =
                ByteArrayInputStream("captured".toByteArray())
        }
        assertEquals("identity", decoder.encoding)
        val buffer = Buffer()
        buffer.writeAll(decoder.decode(ByteArrayInputStream(ByteArray(0))).source())
        assertEquals("captured", buffer.readUtf8())
    }

    // --- Export format (F052, F055) ---

    @Test
    fun exportFormatExtensions() {
        assertEquals("log", ExportFormat.LOG.extension)
        assertEquals("har", ExportFormat.HAR.extension)
    }

    // --- Facade (F062) ---

    @Test
    fun fullFacadeReportsIsOpTrue() {
        assertTrue(Chuckest.isOp)
    }

    // --- Pass-through semantics (F002 prerequisite) ---

    @Test
    fun interceptPassesRequestAndResponseThroughUnchanged() {
        val interceptor = ChuckestInterceptor(context)
        val request = Request.Builder()
            .url("https://example.invalid/payload")
            .post(okhttp3.RequestBody.create("text/plain".toMediaType(), "bytes"))
            .build()
        val response = fixedResponse()
        val chain = FakeChain(request, response)

        val result = interceptor.intercept(chain)

        assertSame(response, result)
        assertEquals(1, chain.proceedCount)
        // the repeatable body is wrapped for bounded capture, so the
        // request object is replaced — but the visible contract (url, method,
        // headers, content length) is preserved, so the server receives the
        // same bytes (F002/F007 pass-through). Full body parity is verified
        // separately with MockWebServer in RequestCaptureTest.
        val seen = chain.seenRequest!!
        assertEquals(request.url, seen.url)
        assertEquals(request.method, seen.method)
        assertEquals(request.headers, seen.headers)
        assertEquals(request.body!!.contentLength(), seen.body!!.contentLength())
    }

    // --- Collector (F055, F027) ---

    @Test
    fun collectorDefaultsMatchDocumentedSafeDefaults() {
        val collector = ChuckestCollector(context)
        assertTrue(collector.showNotification)
        assertEquals(RetentionManager.Period.ONE_WEEK, collector.retentionPeriod)
    }

    @Test
    fun collectorAcceptsExplicitConfiguration() {
        val collector = ChuckestCollector(context, false, RetentionManager.Period.FOREVER)
        collector.showNotification = true
        assertTrue(collector.showNotification)
        assertEquals(RetentionManager.Period.FOREVER, collector.retentionPeriod)
    }

    @Test
    fun writeTransactionsPublicSignatureMatchesDocumentedContract() {
        // Behavioral verification (real storage + content URI) lives in the
        // device suite (ExportIntegrationTest); on the JVM we pin the public
        // signature: Uri? writeTransactions(Context, Long?, ExportFormat).
        val method = ChuckestCollector::class.java.getMethod(
            "writeTransactions",
            Context::class.java,
            java.lang.Long::class.java,
            ExportFormat::class.java,
        )
        assertTrue(java.lang.reflect.Modifier.isPublic(method.modifiers))
        assertEquals(android.net.Uri::class.java, method.returnType)
    }

    // --- Retention manager (F027) ---

    @Test
    fun retentionManagerDefaultsToOneWeek() {
        assertEquals(RetentionManager.Period.ONE_WEEK, RetentionManager(context).period)
    }

    @Test
    fun retentionPeriodsMatchDocumentedValues() {
        val values = RetentionManager.Period.values()
        assertEquals(listOf("ONE_HOUR", "ONE_DAY", "ONE_WEEK", "FOREVER"), values.map { it.name })
        assertEquals(RetentionManager.Period.ONE_DAY, RetentionManager(context, RetentionManager.Period.ONE_DAY).period)
    }
}
