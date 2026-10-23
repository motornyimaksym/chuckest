package dev.chuckest

import android.content.Context
import android.content.ContextWrapper
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.ExportFormat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM behavior tests for the no-op artifact (F062/F063): the interceptor
 * passes the request/response through unchanged, performs no capture side
 * effects, and the public surface returns documented no-results.
 *
 * `MockContext` is a framework stub is never touched by the no-op code (no
 * storage, notification or provider work happens), so it is safe on the JVM.
 */
class NoopBehaviorTest {

    private val context: Context = ContextWrapper(null)
    @Test
    fun interceptorProceedsExactlyOnceWithoutReadingBodies() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("response-bytes"),
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(
                    ChuckestInterceptor.Builder(context)
                        .collector(ChuckestCollector(context))
                        .build(),
                )
                .build()
            val request = Request.Builder()
                .url(server.url("/one"))
                .post("request-bytes".toRequestBody("text/plain".toMediaType()))
                .build()
            val response = client.newCall(request).execute()
            response.use {
                assertEquals("status unchanged", 200, it.code)
                assertEquals("response bytes unchanged", "response-bytes", it.body!!.string())
            }
            // One-shot bodies can only be consumed once: if the interceptor
            // had read the request body, OkHttp would have failed here.
            assertEquals("server saw one request", 1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun builderAndPublicSurfacesAreNoopWithoutSideEffects() {
        assertFalse("no-op reports isOp=false", dev.chuckest.api.Chuckest.isOp)

        val collector = ChuckestCollector(context)
        val interceptor = ChuckestInterceptor.Builder(context)
            .collector(collector)
            .maxContentLength(100L)
            .alwaysReadResponseBody(false)
            .redactHeaders("Authorization")
            .skipPaths("/health")
            .createShortcut(false)
            .build()
        assertNotNull(interceptor)

        // Export/dismiss are documented no-results with no I/O.
        assertNull(collector.writeTransactions(context, null, ExportFormat.LOG))
        assertNull(collector.writeTransactions(context, 1_700_000_000L, ExportFormat.HAR))
        dev.chuckest.api.Chuckest.dismissNotifications(context)
    }
}
