package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.RetentionManager
import dev.chuckest.internal.collection.CollectorDispatcher
import dev.chuckest.internal.collection.LastCleanupState
import dev.chuckest.internal.collection.RetentionMaintenance
import dev.chuckest.internal.collection.TransactionWriter
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.model.Transaction.Status
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * lifecycle tests (T-F009, T-F023, T-F024):
 *
 * - parallel response streams produce isolated logical ids and exactly one
 * terminal transition per transaction;
 * - caller bytes/exceptions are identical to an uninstrumented client;
 * - close-before-read finalizes without hanging;
 * - memory bound for a large body with the default capture budget.
 *
 * Storage dispatch fails on JVM stubs and is contained by design; the
 * dispatcher-level test runs on a fake writer so id isolation and ordering are
 * asserted deterministically, and the interceptor-level test asserts
 * event counts, caller bytes and recorded metadata via the recorder hook.
 */
class ResponseLifecycleTest {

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

    /** Fake writer that records every operation in order (deterministic). */
    private class FakeWriter : TransactionWriter {
        val events = ConcurrentLinkedQueue<String>()
        private val status = ConcurrentHashMap<Long, Status>()

        @Volatile var maxIdValue: Long = 0L

        override fun insertRequest(transaction: Transaction): Boolean {
            if (status[transaction.id] != null && status[transaction.id] != Status.Requested) {
                events.add("insert-rejected-terminal:${transaction.id}")
                return false
            }
            status[transaction.id] = Status.Requested
            events.add("insert:${transaction.id}")
            return true
        }

        override fun applyRequestBody(
            id: Long,
            bodyText: String?,
            isEncoded: Boolean,
            rawBytes: ByteArray?,
        ): Boolean {
            if (status[id] != Status.Requested) {
                events.add("body-rejected-terminal:$id")
                return false
            }
            events.add("body:$id")
            return true
        }

        override fun applyResponse(transaction: Transaction, rawBytes: ByteArray?): Boolean {
            if (status[transaction.id] != Status.Requested) {
                events.add("response-dropped:${transaction.id}")
                return false
            }
            status[transaction.id] = if (transaction.error != null) Status.Failed else Status.Complete
            events.add("response:${transaction.id}")
            return true
        }

        override fun deleteBefore(threshold: Long): Int {
            events.add("deleteBefore:$threshold")
            return 0
        }

        override fun maxId(): Long = maxIdValue

        override fun close() {
            events.add("close")
        }
    }

    private class MemLastCleanup : LastCleanupState {
        @Volatile var persisted: Long = 0L
        override fun load(fallback: Long): Long = if (persisted == 0L) fallback else persisted
        override fun save(timeMillis: Long) { persisted = timeMillis }
    }

    private fun retentionNow(clockValue: Long = 1_700_000_000_000L): RetentionMaintenance {
        val state = MemLastCleanup().also { it.persisted = clockValue - 3L * 3_600_000L }
        return RetentionMaintenance(
            period = RetentionManager.Period.ONE_WEEK,
            now = { clockValue },
            lastCleanup = state,
            deleteBefore = { 0 },
        )
    }

    private fun dispatcher(writer: FakeWriter): CollectorDispatcher =
        CollectorDispatcher(
            writer = writer,
            retention = retentionNow(),
            postOnMain = {},
            executor = CollectorDispatcher.boundedSingleThreadExecutor(256),
        )

    private fun transaction(id: Long = 0L, code: Int? = null, error: String? = null): Transaction =
        Transaction(
            id = id,
            requestDate = 1_700_000_000_000L,
            method = "GET",
            url = "https://example.invalid/path",
            host = "example.invalid",
            path = "/path",
            scheme = "https",
            responseCode = code,
            error = error,
        )

    // ------------------------------------------------------------------
    // Dispatcher-level: concurrent id isolation + terminal transitions (F023)
    // ------------------------------------------------------------------

    @Test
    fun concurrentRequestsProduceDistinctIdsAndOrderedTerminalTransitions() {
        val writer = FakeWriter()
        val d = dispatcher(writer)
        val n = 16
        val ids = ConcurrentLinkedQueue<Long>()
        val ready = CountDownLatch(n)

        repeat(n) { i ->
            Thread {
                try {
                    val id = d.onRequestSent(transaction())
                    ids.add(id)
                    // Terminal response event for the same id.
                    d.onResponseReceived(transaction(id = id, code = 200 + (i % 100)))
                } finally {
                    ready.countDown()
                }
            }.start()
        }
        assertTrue("threads timed out", ready.await(30, TimeUnit.SECONDS))
        assertTrue("queue did not drain", d.awaitIdle(30_000L))
        d.close()

        val ops = writer.events.filterTo(mutableListOf(), { it != "close" })
        // Distinct ids, all in (1..n) since maxId starts at 0.
        assertEquals(n.toLong(), ids.toSet().size.toLong())
        ids.toSet().forEach { id -> assertTrue("id $id out of range", id in 1L..n.toLong()) }

        // Exactly one insert and one terminal response per id, none dropped.
        assertEquals(n, ops.count { it.startsWith("insert:") })
        assertEquals(n, ops.count { it.startsWith("response:") })
        assertEquals(0, ops.count { it.startsWith("response-dropped:") })
        assertEquals(0, ops.count { it.startsWith("insert-rejected-terminal:") })

        // Ordering invariant: insert of an id always precedes its response.
        ids.toSet().forEach { id ->
            val insertAt = ops.indexOf("insert:$id")
            val responseAt = ops.indexOf("response:$id")
            assertTrue("insert for $id missing", insertAt >= 0)
            assertTrue("response for $id missing", responseAt >= 0)
            assertTrue("insert must precede response for $id", insertAt < responseAt)
        }
    }

    // ------------------------------------------------------------------
    // Interceptor-level: parallel streams, caller bytes, exactly-once final
    // ------------------------------------------------------------------

    @Test
    fun parallelStreamsIsolateTransactionsAndFinalizeOnceEach() {
        val n = 8
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val suffix = request.path?.substringAfterLast('/') ?: "x"
                return MockResponse()
                    .setBody("resp-$suffix")
                    .addHeader("Content-Type", "text/plain")
            }
        }

        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val eventsBefore = interceptor.metadataRecorder.eventCount

        val ready = CountDownLatch(n)
        val bodies = arrayOfNulls<String>(n)
        val errors = ConcurrentLinkedQueue<Throwable>()
        repeat(n) { i ->
            Thread {
                try {
                    val call = client.newCall(
                        Request.Builder().url(url("/p$i"))
                            .post("req-$i".toRequestBody("text/plain".toMediaType()))
                            .build(),
                    )
                    val response = call.execute()
                    bodies[i] = response.body!!.string()
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    ready.countDown()
                }
            }.start()
        }
        assertTrue("parallel calls timed out", ready.await(60, TimeUnit.SECONDS))
        assertTrue("calls failed: $errors", errors.isEmpty())

        // Every caller received its own response body.
        repeat(n) { i -> assertEquals("resp-p$i", bodies[i]) }

        // Exactly one request, one request-body and one response event per call.
        assertEquals(
            eventsBefore + 3L * n,
            interceptor.metadataRecorder.eventCount,
        )
        // No capture failures escaped (on JVM the storage dispatch is
        // contained; what matters is that the terminal event fired once each).
    }

    @Test
    fun closeBeforeReadFinalizesWithoutHanging() {
        val body = "a".repeat(1_000_000)
        server.enqueue(MockResponse().setBody(body))

        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val start = System.nanoTime()
        val response = client.newCall(
            Request.Builder().url(url("/big")).get().build(),
        ).execute()
        // Caller closes without reading a single byte.
        response.close()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("close-before-read must not hang (${elapsedMs}ms)", elapsedMs < 15_000)

        // Request + terminal response (zero bytes observed).
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals(200, tx.responseCode)
        assertEquals(0L, tx.responsePayloadSize)
    }

    @Test
    fun repeatedCloseDoesNotDuplicateFinalization() {
        server.enqueue(MockResponse().setBody("abcdef").addHeader("Content-Type", "text/plain"))
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/rc")).get().build(),
        ).execute()
        val text = response.body!!.string() // reads to EOF
        response.close()
        response.close() // idempotent

        assertEquals("abcdef", text)
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        assertEquals("abcdef", tx.responseBody)
        assertEquals(6L, tx.responsePayloadSize)
    }

    // ------------------------------------------------------------------
    // Memory bound for large body (F024)
    // ------------------------------------------------------------------

    @Test
    fun largeBodyDoesNotAccumulateBeyondBudgetInCapture() {
        val body = "b".repeat(800_000)
        server.enqueue(MockResponse().setBody(body))

        val interceptor = ChuckestInterceptor.Builder(context)
            .maxContentLength(250_000L)
            .build()
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val response = client.newCall(
            Request.Builder().url(url("/mem")).get().build(),
        ).execute()
        val callerText = response.body!!.string()
        assertEquals(body, callerText)

        val tx = interceptor.metadataRecorder.lastBuiltTransaction!!
        // Observed size is the real stream length, not the budget.
        assertEquals(800_000L, tx.responsePayloadSize)
        // Display text is the bounded preview with a truncation marker.
        assertNotNull(tx.responseBody)
        assertTrue(tx.responseBody!!.length <= 250_000 + 64)
        assertTrue(tx.responseBody!!.endsWith(RequestCaptureTruncationMarker))
    }

    companion object {
        private const val RequestCaptureTruncationMarker = "\n\n--- Content truncated ---"
    }
}
