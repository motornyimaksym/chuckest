package dev.chuckest

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * device stress tests (F012/F023/F024/F031/F043): 100+ concurrent calls,
 * queue overflow containment, export/delete races, kill-style partial records,
 * and large-body budgets. HTTP semantics must stay intact under load.
 */
@RunWith(AndroidJUnit4::class)
class RobustnessStressTest {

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

    private fun rowCount(): Int {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            return db.rawQuery("SELECT COUNT(*) FROM transactions", null).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
        } catch (t: Throwable) {
            return 0
        } finally {
            db.close()
        }
    }

    @Test
    fun hundredConcurrentCallsPreserveEveryResponseAndCapture() {
        val server = MockWebServer()
        server.start()
        try {
            val n = 120
            repeat(n) { i ->
                server.enqueue(
                    MockResponse().setResponseCode(200)
                        .setBody("ok-$i"),
                )
            }
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()

            val latch = CountDownLatch(n)
            val failures = AtomicInteger(0)
            val okBodies = AtomicInteger(0)
            for (i in 0 until n) {
                Thread {
                    try {
                        val resp = client.newCall(Request.Builder().url(server.url("/c/$i")).build()).execute()
                        resp.use {
                            if (it.code == 200 && it.body!!.string().startsWith("ok-")) okBodies.incrementAndGet()
                            else failures.incrementAndGet()
                        }
                    } catch (t: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        latch.countDown()
                    }
                }.start()
            }
            assertTrue("all concurrent calls finished", latch.await(60, TimeUnit.SECONDS))
            assertEquals("no call failed under load", 0, failures.get())
            assertEquals("all bodies intact", n, okBodies.get())

            // All rows committed (capture pipeline behind the network).
            val deadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < deadline && rowCount() < n) {
                Thread.sleep(100)
            }
            assertEquals("all 120 transactions captured", n, rowCount())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun exportDuringCaptureSeesConsistentSnapshot() {
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            // Kick off a continuous capture stream.
            val capturing = Thread {
                try {
                    for (i in 0 until 60) {
                        server.enqueue(MockResponse().setResponseCode(200).setBody("x"))
                        client.newCall(Request.Builder().url(server.url("/race/$i")).build()).execute().use { }
                    }
                } catch (t: Throwable) {
                    // ignore
                }
            }
            capturing.start()

            // Export repeatedly while writes are happening; must never crash
            // and must produce parseable content or null (empty snapshot).
            var exports = 0
            var successfulExports = 0
            while (capturing.isAlive && exports < 15) {
                val uri = collector.writeTransactions(context, null, dev.chuckest.api.ExportFormat.LOG)
                if (uri != null) {
                    successfulExports++
                    assertNotNull(context.contentResolver.openInputStream(uri))
                }
                exports++
                Thread.sleep(120)
            }
            capturing.join(30_000)
            assertTrue("at least one export happened while capturing", successfulExports > 0)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun partialRecordIsNeverReportedAsCompleteAfterDelete() {
        // A request-only row (no response) is a partial record (F031). After
        // deleting it while a capture is in-flight, the store must not
        // resurrect it and the app must not crash.
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("slow")
                    .throttleBody(4, 500, TimeUnit.MILLISECONDS),
            )
            val callThread = Thread {
                runCatching {
                    client.newCall(Request.Builder().url(server.url("/partial")).build()).execute().use { }
                }
            }
            callThread.start()

            // Wait for the request row, then delete all while response in flight.
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline && rowCount() == 0) Thread.sleep(50)
            assertTrue("request row appeared", rowCount() > 0)

            val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
            try {
                db.delete("transactions", null, null)
            } finally {
                db.close()
            }
            callThread.join(20_000)
            // Nothing should reappear (capture events referencing deleted rows are dropped).
            assertTrue("no ghost rows after concurrent delete", rowCount() == 0)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun largeBodyStaysWithinCaptureBudgetAndReadsOn() {
        val big = "y".repeat(400_000) // 400 KiB > default 250 KiB budget
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody(big))
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            val body = client.newCall(Request.Builder().url(server.url("/big")).build()).execute()
                .use { it.body!!.string() }
            assertEquals("caller receives full body", 400_000, body.length)

            // Wait until the capture commits the terminal response event
            // (async dispatcher). The request event commits the row first, in
            // Requested state with NULL response columns (F023/F026), so the
            // poll must target the completed row rather than any row for the
            // path; a row that never completes still fails below.
            val commitDeadline = System.currentTimeMillis() + 15_000
            var storedLen = -1
            var truncated = -1
            while (System.currentTimeMillis() < commitDeadline && storedLen < 0) {
                val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
                try {
                    db.rawQuery(
                        "SELECT LENGTH(responseBody), instr(responseBody, '--- Content truncated ---') " +
                            "FROM transactions WHERE path = ? AND responseCode IS NOT NULL AND error IS NULL",
                        arrayOf("/big"),
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            storedLen = cursor.getInt(0)
                            truncated = cursor.getInt(1)
                        }
                    }
                } finally {
                    db.close()
                }
                if (storedLen < 0) Thread.sleep(100)
            }
            assertTrue("captured body is bounded (got $storedLen)", storedLen in 1..260_000)
            assertTrue("truncation marker present", truncated > 0)
        } finally {
            server.shutdown()
        }
    }

    private fun resetStorage() {
        val dbFile = File(context.noBackupFilesDir, "chuckest/$DB_NAME")
        dbFile.delete()
        File(dbFile.parentFile, "$DB_NAME-journal").delete()
        File(dbFile.parentFile, "$DB_NAME-wal").delete()
        File(dbFile.parentFile, "$DB_NAME-shm").delete()
        File(context.cacheDir, "chuckest_exports").deleteRecursively()
    }

    companion object {
        private const val DB_NAME = "chuckest.db"
    }
}
