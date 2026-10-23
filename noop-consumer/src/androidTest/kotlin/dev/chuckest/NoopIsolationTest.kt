package dev.chuckest

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.Chuckest
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.ExportFormat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * instrumentation against a RELEASE build of the no-op consumer.
 * Proves that release no-op carries no inspector side effects: no database,
 * no provider, no notifications, no shortcuts, no export results, and the
 * request/response stream is passed through byte-identical.
 */
@RunWith(AndroidJUnit4::class)
class NoopIsolationTest {

    private val context: Context =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test
    fun interceptorPassesThroughBytesWithoutSideEffects() {
        val payload = ByteArray(4096) { i -> (i % 251).toByte() }
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(201)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setBody(okio.Buffer().write(payload)),
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(ChuckestCollector(context)).build())
                .build()
            val response = client.newCall(Request.Builder().url(server.url("/passthrough")).build()).execute()
            response.use {
                assertEquals("status passes through", 201, it.code)
                assertEquals("body bytes identical", payload.contentToString(), it.body!!.bytes().contentToString())
            }
        } finally {
            server.shutdown()
        }

        // No capture artifacts: no database, no payload dir, no notification.
        assertFalse("no db file", context.getDatabasePath("chuckest.db").exists())
        assertFalse("no payload dir", File(context.filesDir, "chuckest_payloads").exists())
        assertFalse("no export cache", File(context.cacheDir, "chuckest_exports").exists())

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            for (n in nm.activeNotifications) {
                assertFalse("no HTTP-activity notification", n.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "HTTP transactions")
            }
        } else {
            // API < 23 exposes no active-notification enumeration, so the posted
            // notification cannot be inspected here; the no-op notification
            // isolation is asserted on the API 23+ device legs.
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val shortcutManager = context.getSystemService(Context.SHORTCUT_SERVICE) as android.content.pm.ShortcutManager
            assertTrue("no inspector shortcut", shortcutManager.dynamicShortcuts.none { it.id == "chuckest_inspector" })
        }
    }

    @Test
    fun publicNoopResultsAreDocumentedAndSideEffectFree() {
        assertFalse("isOp=false", Chuckest.isOp)
        assertNull("writeTransactions returns null", ChuckestCollector(context).writeTransactions(context, null, ExportFormat.LOG))

        // Provider authority must not exist.
        val uri = Uri.parse("content://${context.packageName}.chuckest.export.provider/missing.log")
        assertNull("export provider absent", context.contentResolver.getType(uri))

        // Dismiss is a safe no-op.
        Chuckest.dismissNotifications(context)
    }
}
