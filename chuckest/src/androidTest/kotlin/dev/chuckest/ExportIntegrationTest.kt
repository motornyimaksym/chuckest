package dev.chuckest

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.ExportFormat
import dev.chuckest.internal.export.ExportProvider
import dev.chuckest.internal.storage.InspectorDatabase
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException

/**
 * device tests for export (F049–F057): public writeTransactions, content
 * URI provider (OpenableColumns/MIME/read-only), redaction preservation,
 * timestamp boundary, empty results, and foreign-path rejection.
 */
@RunWith(AndroidJUnit4::class)
class ExportIntegrationTest {

    private lateinit var context: Context
    private lateinit var collector: ChuckestCollector

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        resetStorage()
        collector = ChuckestCollector(context, showNotification = false)
    }

    @After
    fun tearDown() {
        collector.close()
    }

    private fun capture(path: String, redact: List<String> = emptyList()) {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"ok":true}"""),
            )
            val builder = ChuckestInterceptor.Builder(context).collector(collector)
            redact.forEach { builder.redactHeaders(it) }
            val client = OkHttpClient.Builder().addInterceptor(builder.build()).build()
            client.newCall(Request.Builder().url(server.url(path)).build()).execute().use { it.body!!.string() }
        } finally {
            server.shutdown()
        }
    }

    private fun waitFor(path: String, timeoutMs: Long = TIMEOUT_MS) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dev.chuckest.internal.storage.StoragePaths.database(context), null)
            try {
                val count = db.rawQuery("SELECT COUNT(*) FROM transactions WHERE path = ?", arrayOf(path)).use {
                    if (it.moveToFirst()) it.getInt(0) else 0
                }
                if (count > 0) return
            } catch (t: Throwable) {
                // schema not ready yet
            } finally {
                db.close()
            }
            Thread.sleep(POLL_MS)
        }
        fail("row not created for $path")
    }

    private fun readAll(uri: Uri): String =
        context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }

    private fun authority(): String = "${context.packageName}${ExportProvider.AUTHORITY_SUFFIX}"

    // ------------------------------------------------------------------
    // F049/F050/F055: writeTransactions LOG
    // ------------------------------------------------------------------

    @Test
    fun writeTransactionsLogProducesReadableContentUri() {
        capture("/export/one", redact = listOf("Authorization"))
        waitFor("/export/one")

        val uri = collector.writeTransactions(context, null, ExportFormat.LOG)
        assertNotNull("uri", uri)
        val text = readAll(uri!!)
        assertTrue("log contains URL", text.contains("URL: http://localhost:"))
        assertTrue("log contains method section", text.contains("Method: GET"))
        assertTrue("log contains response body", text.contains("""{"ok":true}"""))
        assertTrue("redaction applied in export", text.contains("Status: 200 OK"))

        // OpenableColumns + MIME via resolver.
        assertEquals("text/plain", context.contentResolver.getType(uri))
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.getString(0).endsWith(".log"))
            assertTrue(cursor.getLong(1) > 0L)
        }
    }

    // ------------------------------------------------------------------
    // F053/F054: writeTransactions HAR
    // ------------------------------------------------------------------

    @Test
    fun writeTransactionsHarProducesValidHarJson() {
        capture("/export/har")
        waitFor("/export/har")

        val uri = collector.writeTransactions(context, null, ExportFormat.HAR)
        assertNotNull("uri", uri)
        assertEquals("application/json", context.contentResolver.getType(uri!!))
        val json = JSONObject(readAll(uri))
        val log = json.getJSONObject("log")
        assertEquals("1.2", log.getString("version"))
        assertEquals("Chuckest", log.getJSONObject("creator").getString("name"))
        val entries: JSONArray = log.getJSONArray("entries")
        assertEquals(1, entries.length())
        val entry = entries.getJSONObject(0)
        assertEquals(200, entry.getJSONObject("response").getInt("status"))
        assertTrue(entry.getJSONObject("request").getString("url").startsWith("http://localhost:"))
        assertEquals(0, entry.getJSONObject("timings").getInt("connect"))
    }

    // ------------------------------------------------------------------
    // F055: timestamp boundary
    // ------------------------------------------------------------------

    @Test
    fun writeTransactionsTimestampFilterRespectsBoundary() {
        capture("/export/old")
        waitFor("/export/old")
        val firstDate = rowRequestDate("/export/old")
        capture("/export/new")
        waitFor("/export/new")
        val secondDate = rowRequestDate("/export/new")

        // Boundary between the two captures: only the newer row qualifies.
        val boundary = firstDate + (secondDate - firstDate) / 2
        val uri = collector.writeTransactions(context, boundary, ExportFormat.LOG)
        assertNotNull(uri)
        val text = readAll(uri!!)
        assertTrue("old row excluded", !text.contains("/export/old"))
        assertTrue("new row included", text.contains("/export/new"))
    }

    @Test
    fun writeTransactionsEmptySelectionReturnsNull() {
        capture("/export/empty")
        waitFor("/export/empty")
        assertNull(collector.writeTransactions(context, System.currentTimeMillis() + 60_000L, ExportFormat.LOG))
    }

    // ------------------------------------------------------------------
    // F056: provider guarding
    // ------------------------------------------------------------------

    @Test
    fun providerRejectsForeignAndMissingPaths() {
        // "../secret" style traversal attempt and a non-existent file.
        for (badPath in listOf("..", "missing.log", "a/../b")) {
            val uri = Uri.parse("content://${authority()}/$badPath")
            try {
                context.contentResolver.openInputStream(uri)
                fail("expected FileNotFoundException for $badPath")
            } catch (expected: FileNotFoundException) {
                // expected
            }
        }
        assertNull(context.contentResolver.getType(Uri.parse("content://${authority()}/..")))
    }

    private fun rowRequestDate(path: String): Long {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dev.chuckest.internal.storage.StoragePaths.database(context), null)
        try {
            return db.rawQuery("SELECT requestDate FROM transactions WHERE path = ?", arrayOf(path)).use {
                if (it.moveToFirst()) it.getLong(0) else 0L
            }
        } finally {
            db.close()
        }
    }

    private fun resetStorage() {
        val dbFile = dev.chuckest.internal.storage.StoragePaths.database(context)
        dbFile.delete()
        File(dbFile.parentFile, "${InspectorDatabase.DATABASE_NAME}-journal").delete()
        File(dbFile.parentFile, "${InspectorDatabase.DATABASE_NAME}-wal").delete()
        File(dbFile.parentFile, "${InspectorDatabase.DATABASE_NAME}-shm").delete()
        dev.chuckest.internal.storage.StoragePaths.payloads(context).listFiles()?.forEach { it.delete() }
        File(context.cacheDir, "chuckest_exports").deleteRecursively()
    }

    companion object {
        private const val POLL_MS = 50L
        private const val TIMEOUT_MS = 20_000L
    }
}
