package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.RetentionManager
import dev.chuckest.internal.capture.*
import dev.chuckest.internal.collection.*
import dev.chuckest.internal.export.CurlExporter
import dev.chuckest.internal.model.Transaction
import okhttp3.Request
import okio.Buffer
import okio.Source
import okio.Timeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class SecurityRegressionTest {
    @Test fun curlRoundTripsArgumentsWithoutExecutingUrlOrHeaderCode() {
        val marker = File.createTempFile("chuckest-marker", ".txt").apply { delete() }
        val captured = File.createTempFile("chuckest-arguments", ".bin")
        try {
            val url = "https://example.invalid/\$(touch\$IFS${marker.absolutePath})?a=1&b=2"
            val body = "'quoted'\n\$HOME `command` \\\"synthetic\\\""
            val header = "secret'\$(touch ${marker.absolutePath})"
            val command = CurlExporter.toCurl(Transaction(method = "POST", url = url, requestHeaders = listOf("X-Test" to header), requestBody = body))
            val process = ProcessBuilder("sh", "-c", "curl() { printf '%s\\0' \"\$@\" > \"\$CHUCKEST_ARGUMENT_FILE\"; }\n$command")
                .apply { environment()["CHUCKEST_ARGUMENT_FILE"] = captured.absolutePath }.redirectErrorStream(true).start()
            val diagnostic = process.inputStream.bufferedReader().readText()
            assertEquals(diagnostic, 0, process.waitFor())
            assertFalse("No shell substitution may execute", marker.exists())
            val args = captured.readText().split('\u0000').dropLast(1)
            assertEquals(listOf("--request", "POST", "--header", "X-Test: $header", "--data-binary", body, "--", url), args)
        } finally { marker.delete(); captured.delete() }
    }

    @Test fun shortSessionsPersistRetentionBaselineAndDeleteOldRecords() {
        var saved: Long? = null
        val rows = mutableMapOf<Long, Long>()
        val state = object : LastCleanupState {
            override fun load(fallback: Long) = saved ?: fallback
            override fun save(timeMillis: Long) { saved = timeMillis }
        }
        repeat(30) { day ->
            val now = 1_000_000L + day * 86_400_000L
            rows[day.toLong()] = now
            val maintenance = RetentionMaintenance(RetentionManager.Period.ONE_WEEK, { now }, state, { cutoff ->
                val expired = rows.filterValues { it <= cutoff }.keys
                expired.forEach { rows.remove(it) }; expired.size
            })
            maintenance.doMaintenance()
            assertNotNull(saved)
        }
        assertEquals((23L..29L).toSet(), rows.keys)
    }

    @Test fun concurrentRequestBodyFinalizationRetainsItsOwnSnapshot() {
        val recorder = MetadataRecorder(ChuckestCollector(ContextWrapper(null), false)) { emptySet() }
        val a = recorder.recordRequest(Request.Builder().url("https://a.invalid/graphql").header("X-APOLLO-OPERATION-NAME", "A").build())
        recorder.recordRequest(Request.Builder().url("https://b.invalid/graphql").header("X-APOLLO-OPERATION-NAME", "B").build())
        val result = recorder.recordRequestBody(a, RequestCapture.Result(byteArrayOf(65), "A body", false, 1, false))
        assertEquals(a.url, result.url)
        assertEquals(a.graphQlOperationName, result.graphQlOperationName)
        assertEquals("A body", result.requestBody)
    }

    @Test fun drainStopsAtByteBudgetAndMarksPartial() {
        var read = 0L
        val upstream = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                sink.write(ByteArray(byteCount.toInt())); read += byteCount; return byteCount
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }
        val tee = BoundedTeeSource(upstream, 16)
        DepletingSource(tee, byteBudget = 1024).close()
        assertEquals(1024L, read)
        assertEquals(16, tee.capturedBytes().size)
        assertTrue(tee.isPartial)
    }

    @Test fun drainDeadlineIsFiniteAndRestoresCallerTimeout() {
        val timeout = Timeout().deadline(10, TimeUnit.SECONDS)
        val previous = timeout.deadlineNanoTime()
        var closed = false
        val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                while (true) { timeout.throwIfReached(); Thread.yield() }
            }
            override fun timeout() = timeout
            override fun close() { closed = true }
        }
        val start = System.nanoTime()
        DepletingSource(source, timeBudgetNanos = 10_000_000L).close()
        assertTrue(closed)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1000)
        assertEquals(previous, timeout.deadlineNanoTime())
    }

    @Test fun jsonFormattingHonorsBudgetBeforeAllocatingHugeOutput() {
        val loader = JsonBudgetProcessProbe::class.java.classLoader
        val paths = generateSequence(loader) { it.parent }.filterIsInstance<java.net.URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.map { File(it.toURI()).absolutePath }.toList()
        val classpath = (paths + System.getProperty("java.class.path").split(File.pathSeparator)).distinct().joinToString(File.pathSeparator)
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath,
            "-Xmx32m", "-cp", classpath, "dev.chuckest.JsonBudgetProcessProbe").redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
    }
}
