package dev.chuckest.benchmark

import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Debug
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSink
import okio.blackholeSink
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

/** Real release-profile workloads. No modeled values or simulated delays. */
class PerformanceDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val capturing get() = BuildConfig.PROFILE in setOf("core", "full")
    private val database get() = File(context.noBackupFilesDir, "chuckest/chuckest.db")
    private val payloads get() = File(context.noBackupFilesDir, "chuckest/chuckest_payloads")

    @Test fun measureMatchedWorkloads() {
        require(BuildConfig.BENCHMARK_SAMPLES >= 3)
        File(context.noBackupFilesDir, "chuckest").deleteRecursively()
        context.getSharedPreferences("chuckest_retention", 0).edit().clear().commit()
        val report = JSONObject().put("schema_version", 1).put("kind", "android-performance-raw")
            .put("measurement", "android-device").put("source_commit", BuildConfig.SOURCE_COMMIT)
            .put("profile", BuildConfig.PROFILE).put("build_type", "release")
            .put("api", Build.VERSION.SDK_INT).put("device", Build.FINGERPRINT)
            .put("samples_per_case", BuildConfig.BENCHMARK_SAMPLES).put("warmups", 1)
        val cases = JSONObject()
        for (scenario in listOf("large_request", "large_response", "compressed_expansion", "concurrency", "db_retention")) {
            val samples = JSONArray()
            repeat(BuildConfig.BENCHMARK_SAMPLES + 1) { iteration ->
                val sample = measure(scenario)
                if (iteration > 0) samples.put(sample)
            }
            cases.put(scenario, samples)
        }
        report.put("cases", cases)
        val file = File(context.getExternalFilesDir(null), "performance.json")
        val temp = File(file.parentFile, ".performance.tmp")
        temp.writeText(report.toString())
        check(temp.renameTo(file))
        assertTrue(file.length() > 0)
    }

    private fun measure(scenario: String): JSONObject {
        val server = MockWebServer()
        server.start()
        var handle = Profile.create(context)
        val pool = Executors.newFixedThreadPool(8)
        try {
            // Initialize the real collector/storage outside the measured operation.
            val initialCount = rowCount()
            server.enqueue(MockResponse().setBody("warmup"))
            execute(handle, Request.Builder().url(server.url("/initialize")).build())
            awaitCaptures(initialCount + 1)
            val beforeCount = rowCount()
            if (scenario == "db_retention") {
                prepareRetention()
                handle.close()
                handle.client.connectionPool.evictAll()
                handle.client.dispatcher.executorService.shutdown()
                handle = Profile.create(context)
            }
            val peakJava = AtomicLong(javaHeap())
            val peakNative = AtomicLong(Debug.getNativeHeapAllocatedSize())
            val running = AtomicBoolean(true)
            val sampler = Thread {
                while (running.get()) {
                    updatePeak(peakJava, javaHeap())
                    updatePeak(peakNative, Debug.getNativeHeapAllocatedSize())
                    Thread.sleep(5)
                }
            }
            sampler.start()
            val javaBefore = javaHeap()
            val nativeBefore = Debug.getNativeHeapAllocatedSize()
            val cpuStart = Process.getElapsedCpuTime()
            val started = System.nanoTime()
            var expected = 1
            var transferred = 0L
            var maxCallMs = 0.0
            try {
                when (scenario) {
                    "large_request" -> {
                        server.enqueue(MockResponse().setBody("ok"))
                        val body = object : RequestBody() {
                            override fun contentType(): MediaType? = null
                            override fun contentLength() = 2L * 1024 * 1024
                            override fun writeTo(sink: BufferedSink) { repeat(256) { sink.write(ByteArray(8192) { 65 }) } }
                        }
                        execute(handle, Request.Builder().url(server.url("/upload")).post(body).build())
                        transferred = server.takeRequest().let { first ->
                            // The first queued request is the unmeasured initialization.
                            if (first.path == "/initialize") server.takeRequest().bodySize else first.bodySize
                        }
                        assertEquals(2L * 1024 * 1024, transferred)
                    }
                    "large_response" -> {
                        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(2 * 1024 * 1024) { 65 })))
                        transferred = execute(handle, Request.Builder().url(server.url("/download")).build())
                        assertEquals(2L * 1024 * 1024, transferred)
                    }
                    "compressed_expansion" -> {
                        val bytes = java.io.ByteArrayOutputStream()
                        GZIPOutputStream(bytes).use { out -> repeat(1024) { out.write(ByteArray(8192) { 65 }) } }
                        server.enqueue(MockResponse().setHeader("Content-Encoding", "gzip").setHeader("Content-Type", "text/plain").setBody(Buffer().write(bytes.toByteArray())))
                        transferred = execute(handle, Request.Builder().url(server.url("/gzip")).build())
                        assertEquals(8L * 1024 * 1024, transferred)
                    }
                    "concurrency" -> {
                        expected = 100
                        repeat(expected) { server.enqueue(MockResponse().setBody("synthetic response")) }
                        val futures = (0 until expected).map { id -> pool.submit<Pair<Long, Double>> {
                            val start = System.nanoTime()
                            val bytes = execute(handle, Request.Builder().url(server.url("/concurrent/$id")).build())
                            bytes to (System.nanoTime() - start) / 1_000_000.0
                        } }
                        val completed = futures.map { it.get(30, TimeUnit.SECONDS) }
                        transferred = completed.sumOf { it.first }
                        maxCallMs = completed.maxOf { it.second }
                    }
                    "db_retention" -> {
                        server.enqueue(MockResponse().setBody("retention trigger"))
                        transferred = execute(handle, Request.Builder().url(server.url("/retention")).build())
                        if (!capturing) {
                            val baseline = File(context.noBackupFilesDir, "retention-baseline.db")
                            SQLiteDatabase.openDatabase(baseline.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                                assertEquals(50_000, it.delete("transactions", "requestDate <= ?", arrayOf((System.currentTimeMillis() - 3_600_000L).toString())))
                            }
                        }
                    }
                }
                awaitCaptures(if (scenario == "db_retention") null else beforeCount + expected)
                if (scenario == "db_retention" && capturing) {
                    SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery("SELECT COUNT(*) FROM transactions WHERE url = 'https://expired.invalid'", null).use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
                    }
                }
            } finally {
                running.set(false)
                sampler.join(5000)
            }
            val elapsed = (System.nanoTime() - started) / 1_000_000.0
            val rawMax = payloads.listFiles().orEmpty().filter { it.isFile }.maxOfOrNull { it.length() } ?: 0L
            if (capturing) assertTrue("captured previews bounded", rawMax <= 250_000L)
            else assertFalse("baseline/no-op must not create inspector storage", database.exists())
            val captured = if (capturing) captureSizes(scenario) else Triple(0L, 0L, 0L)
            return JSONObject().put("elapsed_ms", elapsed).put("max_call_ms", maxCallMs)
                .put("captured_request_bytes", captured.first).put("captured_response_bytes", captured.second).put("decoded_response_bytes", captured.third).put("cpu_ms", Process.getElapsedCpuTime() - cpuStart)
                .put("java_heap_peak_bytes", peakJava.get()).put("java_heap_delta_bytes", (peakJava.get() - javaBefore).coerceAtLeast(0))
                .put("native_heap_peak_bytes", peakNative.get()).put("native_heap_delta_bytes", (peakNative.get() - nativeBefore).coerceAtLeast(0))
                .put("observed_capture_bytes", rawMax).put("transferred_bytes", transferred).put("requests", expected)
        } finally {
            pool.shutdownNow()
            handle.close()
            handle.client.connectionPool.evictAll()
            handle.client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }

    private fun captureSizes(scenario: String): Triple<Long, Long, Long> {
        val path = when (scenario) {
            "large_request" -> "/upload"
            "large_response" -> "/download"
            "compressed_expansion" -> "/gzip"
            "db_retention" -> "/retention"
            else -> "/concurrent/99"
        }
        return SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT requestRawPath, responseRawPath, responseBody FROM transactions WHERE path = ? ORDER BY id DESC LIMIT 1", arrayOf(path)).use { cursor ->
                check(cursor.moveToFirst()) { "Measured capture is missing: $path" }
                val request = cursor.getString(0)?.let { File(payloads, it).length() } ?: 0L
                val response = cursor.getString(1)?.let { File(payloads, it).length() } ?: 0L
                val decoded = cursor.getString(2)?.removeSuffix("\n\n--- Content truncated ---")?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L
                Triple(request, response, decoded)
            }
        }
    }

    private fun execute(handle: ClientHandle, request: Request): Long = handle.client.newCall(request).execute().use {
        assertEquals(200, it.code)
        it.body!!.source().readAll(blackholeSink())
    }

    private fun rowCount(): Int {
        if (!capturing || !database.exists()) return 0
        return SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM transactions WHERE responseCode IS NOT NULL", null).use { it.moveToFirst(); it.getInt(0) }
        }
    }
    private fun awaitCaptures(minimum: Int? = null) {
        if (!capturing) return
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        do {
            val pending = if (!database.exists()) 1 else SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT COUNT(*) FROM transactions WHERE responseCode IS NULL", null).use { it.moveToFirst(); it.getInt(0) }
            }
            if (database.exists() && pending == 0 && (minimum == null || rowCount() >= minimum)) return
            Thread.sleep(2)
        } while (System.nanoTime() < end)
        error("Capture writer did not finish the measured workload")
    }
    private fun prepareRetention() {
        val file = if (capturing) database else File(context.noBackupFilesDir, "retention-baseline.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            if (!capturing) {
                val existing = db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'transactions'", null).use { it.moveToFirst() }
                if (!existing) {
                    val schema = InstrumentationRegistry.getInstrumentation().context.assets.open("retention-schema.sql").bufferedReader().use { it.readText() }
                    schema.split(';').filter { it.isNotBlank() }.forEach { db.execSQL(it) }
                }
                db.delete("transactions", null, null)
            }
            val statement = db.compileStatement("INSERT INTO transactions (requestDate, url) VALUES (?, ?)")
            db.beginTransaction()
            try {
                repeat(50_000) {
                    statement.bindLong(1, System.currentTimeMillis() - 86_400_000L)
                    statement.bindString(2, "https://expired.invalid")
                    statement.executeInsert()
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction(); statement.close() }
        }
        context.getSharedPreferences("chuckest_retention", 0).edit().putLong("last_cleanup", System.currentTimeMillis() - 7_200_001L).commit()
    }
    private fun updatePeak(peak: AtomicLong, value: Long) {
        while (true) {
            val previous = peak.get()
            if (value <= previous || peak.compareAndSet(previous, value)) return
        }
    }
    private fun javaHeap() = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
}
