package dev.chuckest.api

import android.content.Context
import android.content.Intent
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * no-op contract tests: identical public surface, no side effects,
 * pass-through behavior and the documented no-result export (F062).
 *
 * Android is available only as JVM stubs (constructor plumbing); release
 * side-effect absence is verified on a device.
 */
class NoOpApiContractTest {

    // Concrete Context for JVM unit tests: the no-op API only stores the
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

    @Test
    fun noOpFacadeReportsIsOpFalse() {
        assertFalse(Chuckest.isOp)
    }

    @Test
    fun noOpLaunchIntentIsEmptyAndDismissIsSideEffectFree() {
        val intent: Intent = Chuckest.getLaunchIntent(context)
        assertNull(intent.action)
        Chuckest.dismissNotifications(context)
    }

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
        assertSame(request, chain.seenRequest)
    }

    @Test
    fun builderSharesValidationSemanticsWithFullImplementation() {
        val error = runCatching { ChuckestInterceptor.Builder(context).maxContentLength(-1) }
            .exceptionOrNull()
        assertTrue("expected IllegalArgumentException, was $error", error is IllegalArgumentException)

        // Full builder surface compiles and builds; every call returns the builder.
        val built: ChuckestInterceptor = ChuckestInterceptor.Builder(context)
            .maxContentLength(0)
            .collector(ChuckestCollector(context))
            .redactHeaders("X-Api-Key")
            .alwaysReadResponseBody(true)
            .addBodyDecoder(object : BodyDecoder {
                override fun decodeRequest(request: Request, body: ByteString): String? = null
                override fun decodeResponse(response: Response, body: ByteString): String? = null
            })
            .addContentEncodingDecoder(object : ContentEncodingDecoder {
                override val encoding = "identity"
                override fun decode(capturedInput: java.io.InputStream): java.io.InputStream = capturedInput
            })
            .skipPaths("/health")
            .skipPaths(Regex("/assets/.*"))
            .skipDomains("Example.Com")
            .skipDomains(Regex(".*\\.internal\\.invalid"))
            .createShortcut(false)
            .build()
        assertNotNull(built)
    }

    @Test
    fun runtimeRedactHeaderIsSideEffectFree() {
        val interceptor = ChuckestInterceptor(context)
        interceptor.redactHeader("X-Token")
    }

    @Test
    fun collectorDefaultsAndExportNoResult() {
        val collector = ChuckestCollector(context)
        assertTrue(collector.showNotification)
        assertEquals(RetentionManager.Period.ONE_WEEK, collector.retentionPeriod)
        assertNull(collector.writeTransactions(context, null, ExportFormat.LOG))
        assertNull(collector.writeTransactions(context, 1_700_000_000L, ExportFormat.HAR))
        assertNull(collector.writeTransactions(context, null))
    }

    @Test
    fun retentionContractMatchesFullSurface() {
        assertEquals(RetentionManager.Period.ONE_WEEK, RetentionManager(context).period)
        assertEquals(
            listOf("ONE_HOUR", "ONE_DAY", "ONE_WEEK", "FOREVER"),
            RetentionManager.Period.values().map { it.name },
        )
    }

    @Test
    fun exportFormatExtensions() {
        assertEquals("log", ExportFormat.LOG.extension)
        assertEquals("har", ExportFormat.HAR.extension)
    }
}
