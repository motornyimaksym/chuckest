package dev.chuckest

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.Chuckest
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * device tests for the live transaction list (F028-F029, F032-F034, F047).
 *
 * Fixture strategy:
 * - rows are seeded through the public capture path: an [OkHttpClient] with
 * [ChuckestInterceptor] + a per-test [ChuckestCollector] against a local
 * MockWebServer, so invalidation, redaction and payload capture run for
 * real;
 * - the 10k corpus is inserted with direct SQL (schema created by one real capture first) to keep the test fast;
 * - the list screen is launched by its public component name
 * `dev.chuckest.internal.ui.MainActivity`; the detail screen by
 * `dev.chuckest.internal.ui.TransactionDetailsActivity`;
 * - every test starts from a deleted `chuckest.db` file so state is fully
 * deterministic (SQLite recreates the schema on next open).
 */
@RunWith(AndroidJUnit4::class)
class TransactionListUiTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var collector: ChuckestCollector

    @Volatile
    private var listActivity: Activity? = null

    @Volatile
    private var detailActivity: Activity? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        }

        override fun onActivityStarted(activity: Activity) {
        }

        override fun onActivityResumed(activity: Activity) {
            when (activity.javaClass.name) {
                LIST_ACTIVITY -> listActivity = activity
                DETAIL_ACTIVITY -> detailActivity = activity
            }
        }

        override fun onActivityPaused(activity: Activity) {
        }

        override fun onActivityStopped(activity: Activity) {
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        }

        override fun onActivityDestroyed(activity: Activity) {
        }
    }

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        app = context.applicationContext as Application
        resetStorage()
        collector = ChuckestCollector(context, showNotification = false)
        app.registerActivityLifecycleCallbacks(lifecycleCallbacks)
    }

    @After
    fun tearDown() {
        main {
            detailActivity?.finish()
            listActivity?.finish()
        }
        app.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        // Release the collector's store (and its WAL) so the next test's
        // fresh file starts from a clean slate; the close is idempotent.
        collector.close()
    }

    // ------------------------------------------------------------------
    // F032: loading / empty / error states
    // ------------------------------------------------------------------

    @Test
    fun emptyDatabaseShowsDedicatedEmptyState() {
        val activity = startListActivity()
        waitFor("empty state") { emptyStateText(activity) != null }
        val text = emptyStateText(activity)!!
        assertTrue(
            "empty DB must say no transactions captured, got: $text",
            text.contains("No transactions captured"),
        )
        saveScreenshot(activity, "empty")
    }

    @Test
    fun seededRowsRenderNewestFirstWithMetadataAndStatusColors() {
        capture("GET", "/api/alpha")
        capture("POST", "/api/beta", requestBody = """{"x":1}""")
        capture("GET", "/api/gamma", response = MockResponse().setResponseCode(404).setBody("not found"))
        awaitRowCount(3)
        val activity = startListActivity()
        // The adapter count updates synchronously, but rendered rows settle on
        // the next layout pass; wait for the actual content (also pins the
        // newest-first ordering, F032).
        waitFor("list load settled, newest first") {
            val p = visibleRowPaths(activity)
            p.size == 3 && p.first().contains("/api/gamma") && p.last().contains("/api/alpha")
        }

        val gamma = rowFor(activity, "/api/gamma")
        assertEquals("404", gamma.code)
        assertTrue("completed row shows duration", gamma.duration.contains("ms"))
        assertTrue("completed row shows size", gamma.size.endsWith("B"))
        assertEquals("4xx rows use the 4xx color", COLOR_4XX, gamma.codeColor)
        assertFalse(
            "response body must not leak into list rows",
            rowFullText(activity, "/api/gamma").contains("not found"),
        )

        val alpha = rowFor(activity, "/api/alpha")
        assertEquals("200", alpha.code)
        assertEquals("success rows use the default color", COLOR_OK, alpha.codeColor)

        val beta = rowFor(activity, "/api/beta")
        assertEquals("200", beta.code)
        assertTrue("request+response sizes shown", beta.size.endsWith("B"))

        saveScreenshot(activity, "list")
    }

    @Test
    fun corruptedDatabaseShowsErrorStateAndRetryRecovers() {
        capture("GET", "/err/one")
        awaitRowCount(1)
        // Close the collector's store before corrupting: while any connection
        // is open, the WAL file still holds the committed pages and a fresh
        // open reads them instead of the corrupt main file. Closing the last
        // connection checkpoints the WAL into the main file and removes the
        // -wal/-shm, so the corruption below is visible to the next open.
        collector.close()
        val dbFile = File(context.noBackupFilesDir, "chuckest/$DB_NAME")
        File(dbFile.parentFile, "$DB_NAME-journal").delete()
        File(dbFile.parentFile, "$DB_NAME-wal").delete()
        File(dbFile.parentFile, "$DB_NAME-shm").delete()
        dbFile.writeBytes(CORRUPT_BYTES)
        // Sanity: the corruption must be on disk before the activity opens it.
        assertEquals(CORRUPT_BYTES.size.toLong(), dbFile.length())

        val activity = startListActivity()
        waitFor("terminal state after corrupt open") {
            errorTextOf(activity) != null || adapterCount(activity) > 0 || emptyStateText(activity) != null
        }
        assertTrue("expected the error state for a corrupt DB file", errorTextOf(activity) != null)
        assertTrue(errorTextOf(activity)!!.isNotBlank())
        saveScreenshot(activity, "error")

        // Recovery: remove the corrupt file and every auxiliary (the WAL
        // frames still hold the pre-corruption pages); the retry opens a
        // fresh empty DB.
        dbFile.delete()
        File(dbFile.parentFile, "$DB_NAME-journal").delete()
        File(dbFile.parentFile, "$DB_NAME-wal").delete()
        File(dbFile.parentFile, "$DB_NAME-shm").delete()
        click(activity, R.id.chuckest_retry)
        waitFor("recovered empty state") { emptyStateText(activity) != null }
        assertTrue(emptyStateText(activity)!!.contains("No transactions captured"))
    }

    // ------------------------------------------------------------------
    // F032: live updates without manual refresh
    // ------------------------------------------------------------------

    @Test
    fun liveInsertAppearsWithoutManualRefreshAndSelectionSurvives() {
        capture("GET", "/live/one")
        awaitRowCount(1)
        val activity = startListActivity()
        waitVisibleRows(activity, "initial load", listOf("/live/one"))

        longClickRow(activity, 0)
        val state = deleteButtonState(activity)
        assertTrue("long press enters selection mode", state.first)
        assertTrue("one row selected", state.second.contains("(1)"))
        waitFor("selection highlight settled") { rowFor(activity, "/live/one").selected }

        // Second capture through the same collector invalidates the list;
        // no manual refresh is issued from here on.
        capture("GET", "/live/two")
        awaitRowCount(2)
        waitVisibleRows(activity, "live invalidation refresh, newest first", listOf("/live/two", "/live/one"))
        assertTrue("new capture must appear first", visibleRowPaths(activity).first().contains("/live/two"))
        assertTrue("selection must survive the refresh", rowFor(activity, "/live/one").selected)
        assertTrue("selection count unchanged", deleteButtonState(activity).second.contains("(1)"))

        saveScreenshot(activity, "list-live")
    }

    // ------------------------------------------------------------------
    // F033: numeric code prefix and path/GraphQL text filters
    // ------------------------------------------------------------------

    @Test
    fun numericQueryFiltersResponseCodePrefix() {
        capture("GET", "/n/two-hundred")
        capture("POST", "/n/two-oh-one", requestBody = "b", response = MockResponse().setResponseCode(201).setBody("ok"))
        capture("GET", "/n/not-found", response = MockResponse().setResponseCode(404).setBody("nf"))
        capture("GET", "/n/server-error", response = MockResponse().setResponseCode(500).setBody("boom"))
        captureError("/n/transport-error")
        awaitRowCount(5)

        val activity = startListActivity()
        waitVisibleRows(
            activity,
            "load",
            listOf("/n/two-hundred", "/n/two-oh-one", "/n/not-found", "/n/server-error", "/n/transport-error"),
        )

        // Prefix semantics: "2" → 200-299 (error row without a code is out).
        setQuery(activity, "2")
        waitVisibleRows(activity, "q=2", listOf("/n/two-hundred", "/n/two-oh-one"))
        // "20" → 200-209: both seeded rows start with 20.
        setQuery(activity, "20")
        waitVisibleRows(activity, "q=20", listOf("/n/two-hundred", "/n/two-oh-one"))
        // "200" narrows to exactly 200.
        setQuery(activity, "200")
        waitVisibleRows(activity, "q=200", listOf("/n/two-hundred"))
        // "404" matches the exact code (LIKE '404%').
        setQuery(activity, "404")
        waitVisibleRows(activity, "q=404", listOf("/n/not-found"))
        setQuery(activity, "5")
        waitVisibleRows(activity, "q=5", listOf("/n/server-error"))

        // Empty result for a filter is NOT the "no interceptor" empty state.
        setQuery(activity, "999")
        waitFor("q=999 empty") { emptyStateText(activity) != null }
        val emptyText = emptyStateText(activity)!!
        assertTrue("empty search must be distinct from no-data state", emptyText.contains("No transactions match"))
        saveScreenshot(activity, "filter-empty")

        setQuery(activity, "")
        waitVisibleRows(
            activity,
            "query cleared",
            listOf("/n/two-hundred", "/n/two-oh-one", "/n/not-found", "/n/server-error", "/n/transport-error"),
        )
    }

    @Test
    fun textQueryMatchesPathAndGraphQlOperationName() {
        capture("GET", "/users/42")
        capture(
            "POST",
            "/graphql",
            requestBody = """{"query":"{ users { id } }"}""",
            headers = mapOf("x-apollo-operation-name" to "FetchUsers"),
        )
        capture("GET", "/orders/1")
        capture("GET", "/ua/poshuk")
        awaitRowCount(4)

        val activity = startListActivity()
        waitVisibleRows(activity, "load", listOf("/users/42", "/graphql", "/orders/1", "/ua/poshuk"))

        // Path substring OR operation name, case-insensitive (ASCII).
        setQuery(activity, "users")
        waitVisibleRows(activity, "q=users", listOf("/users/42", "/graphql"))
        assertTrue("GraphQL operation shown on the row", rowFor(activity, "/graphql").graphqlText.contains("FetchUsers"))

        setQuery(activity, "ORDERS")
        waitVisibleRows(activity, "q=ORDERS", listOf("/orders/1"))

        setQuery(activity, "graphql")
        waitVisibleRows(activity, "q=graphql", listOf("/graphql"))

        // LIKE metacharacters in user input are not patterns ( escaping).
        setQuery(activity, "_")
        waitFor("q=_ empty") { visibleRowPaths(activity).isEmpty() }

        // Non-ASCII substring matching.
        setQuery(activity, "poshuk")
        waitVisibleRows(activity, "q=unicode", listOf("/ua/poshuk"))
    }

    // ------------------------------------------------------------------
    // F028 / F029 / F034: selection, frozen delete snapshot, confirmation
    // ------------------------------------------------------------------

    @Test
    fun longPressStartsSelectionAndDeleteSelectedRemovesFrozenSnapshot() {
        capture("GET", "/sel/a")
        capture("GET", "/sel/b")
        capture("GET", "/sel/c")
        capture("POST", "/sel/d", requestBody = "d")
        awaitRowCount(4)
        val activity = startListActivity()
        waitVisibleRows(activity, "load", listOf("/sel/d", "/sel/c", "/sel/b", "/sel/a"))
        val idA = rowIdFor("/sel/a")
        val idB = rowIdFor("/sel/b")
        val idC = rowIdFor("/sel/c")
        val idD = rowIdFor("/sel/d")

        // Row order (newest first): d, c, b, a.
        longClickRow(activity, 0) // select d
        assertTrue("long press enters selection", deleteButtonState(activity).second.contains("(1)"))
        clickRow(activity, 1) // select c
        assertTrue("tap toggles in selection mode", deleteButtonState(activity).second.contains("(2)"))
        clickRow(activity, 0) // deselect d
        assertTrue("tap toggles off", deleteButtonState(activity).second.contains("(1)"))
        clickRow(activity, 0) // re-select d
        assertTrue(deleteButtonState(activity).second.contains("(2)"))

        // Confirmation dialog: cancel keeps everything.
        click(activity, R.id.chuckest_delete_selected)
        assertTrue("confirmation dialog shown", confirmVisible(activity))
        assertTrue(confirmMessage(activity).contains("2"))
        click(activity, R.id.chuckest_confirm_cancel)
        assertFalse("dialog hidden after cancel", confirmVisible(activity))
        waitVisibleRows(activity, "cancel keeps rows", listOf("/sel/d", "/sel/c", "/sel/b", "/sel/a"))

        // Race: a new capture commits while the delete is in flight; it is not
        // part of the frozen snapshot and must survive.
        capture("GET", "/sel/e")
        click(activity, R.id.chuckest_delete_selected)
        click(activity, R.id.chuckest_confirm_ok)
        waitFor("delete settled in DB") { rowCount("1 = 1") == 3 }
        waitFor("list shows surviving rows, settled") {
            val p = visibleRowPaths(activity)
            p.size == 3 &&
                p.any { it.contains("/sel/a") } &&
                p.any { it.contains("/sel/b") } &&
                p.any { it.contains("/sel/e") } &&
                p.none { it.contains("/sel/c") || it.contains("/sel/d") }
        }

        val after = deleteButtonState(activity)
        assertFalse("selection cleared after delete", after.first)
        assertEquals("button back to base label", "Delete selected", after.second)

        // Payload cleanup (F029): files for deleted rows are gone, kept rows'
        // payloads remain.
        val payloads = File(context.noBackupFilesDir, "chuckest/$PAYLOAD_DIR").listFiles().orEmpty().map { it.name }
        assertTrue("payload of kept row a remains", payloads.contains("tx_$idA.resp"))
        assertTrue("payload of kept row b remains", payloads.contains("tx_$idB.resp"))
        assertFalse("payload of deleted row c removed", payloads.contains("tx_$idC.resp"))
        assertFalse("request payload of deleted row d removed", payloads.contains("tx_$idD.req"))
        assertFalse("payload of deleted row d removed", payloads.contains("tx_$idD.resp"))
    }

    @Test
    fun clearAllAsksAndAcceptEmptiesTheStore() {
        capture("GET", "/clear/one")
        capture("GET", "/clear/two")
        awaitRowCount(2)
        val activity = startListActivity()
        waitFor("load") { adapterCount(activity) == 2 }

        // Cancel keeps everything.
        click(activity, R.id.chuckest_clear_all)
        assertTrue("confirmation dialog shown", confirmVisible(activity))
        assertTrue(confirmMessage(activity).contains("all"))
        click(activity, R.id.chuckest_confirm_cancel)
        waitFor("cancel keeps rows") { adapterCount(activity) == 2 }

        // Accept empties DB and list; empty state uses the no-data message.
        click(activity, R.id.chuckest_clear_all)
        click(activity, R.id.chuckest_confirm_ok)
        waitFor("cleared in DB") { rowCount("1 = 1") == 0 }
        waitFor("empty state after clear") { emptyStateText(activity) != null }
        assertTrue(emptyStateText(activity)!!.contains("No transactions captured"))
        assertFalse("clear disabled when empty", mainState { activity.findViewById<Button>(R.id.chuckest_clear_all).isEnabled })

        saveScreenshot(activity, "empty-after-clear")
    }

    @Test
    fun recreationRestoresQueryAndPrunesStaleSelection() {
        capture("GET", "/rec/a")
        capture("GET", "/rec/b")
        capture("GET", "/rec/c")
        capture("GET", "/rec/d")
        awaitRowCount(4)
        val activity = startListActivity()
        waitVisibleRows(activity, "load", listOf("/rec/d", "/rec/c", "/rec/b", "/rec/a"))

        // Order: d, c, b, a.
        longClickRow(activity, 0) // d
        clickRow(activity, 2) // b
        assertTrue(deleteButtonState(activity).second.contains("(2)"))

        // b is deleted out-of-band: its selected id is stale after restore.
        deleteRowById(rowIdFor("/rec/b"))
        setQuery(activity, "rec")
        waitVisibleRows(activity, "filtered after stale delete", listOf("/rec/d", "/rec/c", "/rec/a"))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            main { activity.recreate() }
            val restored = waitForNewListActivity(activity)
            waitVisibleRows(restored, "restored load", listOf("/rec/d", "/rec/c", "/rec/a"))
            assertEquals("query restored", "rec", searchQueryOf(restored))
            assertTrue("stale id pruned, one selection left", deleteButtonState(restored).second.contains("(1)"))
            assertTrue("remaining selection still highlighted", rowFor(restored, "/rec/d").selected)
        } else {
            // API < 24 has no Activity.recreate; verify the save half of the
            // contract directly. The restore half runs the same code path as
            // the N+ branch above and is exercised on modern devices.
            val state = Bundle()
            val method = Activity::class.java.getDeclaredMethod("onSaveInstanceState", Bundle::class.java)
            method.isAccessible = true
            main { method.invoke(activity, state) }
            assertEquals("query saved", "rec", state.getString(KEY_QUERY))
            val ids = state.getLongArray(KEY_SELECTED_IDS) ?: longArrayOf()
            assertEquals("stale id already pruned before save", 1, ids.size)
        }
    }

    // ------------------------------------------------------------------
    // F047: list -> detail navigation by id, not-found states
    // ------------------------------------------------------------------

    @Test
    fun rowTapOpensDetailByIdAndMissingOrDeletedIdsShowNotFound() {
        // POST (not GET): OkHttp rejects a GET request with a body, and the
        // request tab shows the captured request body (F047 -> F035 tabs).
        capture("POST", "/det/one", requestBody = """{"k":"v"}""")
        awaitRowCount(1)
        val id = rowIdFor("/det/one")
        val activity = startListActivity()
        waitVisibleRows(activity, "load", listOf("/det/one"))

        clickRow(activity, 0)
        val detail = waitForDetailActivity(null)
        // Title leaves "Loading…" once the worker load has settled.
        waitFor("detail title settled") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }
        assertTrue(
            "title shows method + path, got: ${titleText(detail)}",
            titleText(detail).contains("POST /det/one"),
        )

        // Overview rows (stable IDs,). The remembered-tab state is
        // process-global, so navigate explicitly instead of relying on the
        // initial tab.
        clickTab(detail, R.id.chuckest_tab_overview)
        assertEquals("POST", overviewValue(detail, R.id.chuckest_ov_method))
        assertTrue(
            "overview URL keeps the captured path",
            overviewValue(detail, R.id.chuckest_ov_url).contains("/det/one"),
        )
        assertTrue("status shows the response code", overviewValue(detail, R.id.chuckest_ov_status).contains("200"))

        // Request tab: headers + captured body in the recyclable line list
        // (F035/F043); JSON is pretty-printed for display.
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("\"k\": \"v\"")
        }
        main { detail.finish() }

        // Missing id: working not-found state, no crash.
        val missingDetail = launchDetail(activity, null)
        assertEquals(
            "missing id message",
            context.getString(R.string.chuckest_detail_missing_id),
            titleText(missingDetail),
        )
        main { missingDetail.finish() }

        // Deleted transaction: working not-found state, no crash.
        deleteRowById(id)
        val deletedDetail = launchDetail(activity, id)
        waitFor("deleted detail title settled") {
            titleText(deletedDetail) != context.getString(R.string.chuckest_loading)
        }
        assertTrue("deleted row shows not found", titleText(deletedDetail).contains("not found"))
    }

    @Test
    fun publicLaunchIntentTargetsListScreen() {
        val intent = Chuckest.getLaunchIntent(context)
        assertEquals(LIST_ACTIVITY, intent.component?.className)
        val activity = startListActivity(intent)
        waitFor("list screen after launch intent") { emptyStateText(activity) != null }
    }

    // ------------------------------------------------------------------
    // F032: large list, scrolling, row reuse, metadata-only rows
    // ------------------------------------------------------------------

    @Test
    fun tenThousandRowsLoadScrollAndRecycleWithoutBodiesInRows() {
        // One real capture creates the schema and gives id=1 with the
        // newest timestamp; the rest of the corpus is direct SQL fixtures.
        capture("GET", "/bulk/seed")
        awaitRowCount(1)
        bulkInsert(9_999)

        val activity = startListActivity()
        // Best-effort loading-state capture: the screenshot task is posted to
        // the main looper before the 10k worker query can finish.
        val loadingVisible = mainState { activity.findViewById<View>(R.id.chuckest_loading).visibility == View.VISIBLE }
        if (loadingVisible) {
            saveScreenshot(activity, "loading")
        }
        waitFor("10k load, seed row on top") {
            visibleRowPaths(activity).firstOrNull()?.contains("/bulk/seed") == true
        }

        val topPaths = visibleRowPaths(activity)
        assertTrue("live seed row is newest", topPaths.first().contains("/bulk/seed"))
        // The seed row has the response body "hello" in the DB; none of the
        // rendered row text may contain it (metadata-only projection, F032).
        assertFalse(
            "response body must not appear in the rendered row",
            rowFullText(activity, "/bulk/seed").contains("hello"),
        )

        val recycled = AtomicInteger(0)
        main {
            val list = activity.findViewById<ListView>(R.id.chuckest_list)
            @Suppress("DEPRECATION")
            list.setRecyclerListener { recycled.incrementAndGet() }
            @Suppress("DEPRECATION")
            list.setSelection(9_999)
        }
        waitFor("bottom row visible") { visibleRowPaths(activity).any { it.contains("/bulk/0") } }

        // Rows /bulk/0..99 carry requestBody markers in the DB; the rendered
        // row for /bulk/0 must not contain its body (metadata-only
        // projection, F032).
        assertFalse(
            "request body must not leak into the rendered row",
            rowFullText(activity, "/bulk/0").contains("BODY-MARKER"),
        )
        saveScreenshot(activity, "scrolled-10k")
        assertTrue("row views are recycled while scrolling", recycled.get() > 0)
        assertTrue("only visible rows are inflated", mainState { activity.findViewById<ListView>(R.id.chuckest_list).childCount } < 100)
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    /** One real HTTP round trip captured by the interceptor (public path only). */
    private fun capture(
        method: String,
        path: String,
        requestBody: String? = null,
        headers: Map<String, String> = emptyMap(),
        response: MockResponse = MockResponse().setResponseCode(200).setBody("hello"),
    ) {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(response)
            val interceptor = ChuckestInterceptor.Builder(context).collector(collector).build()
            val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
            val request = Request.Builder()
                .url(server.url(path))
                .apply {
                    headers.forEach { (name, value) -> header(name, value) }
                    if (requestBody != null) {
                        method(method, requestBody.toRequestBody("application/json".toMediaType()))
                    } else if (method != "GET") {
                        method(method, null)
                    }
                }
                .build()
            try {
                client.newCall(request).execute().use { it.body?.string() }
            } catch (e: IOException) {
                // Transport-error fixture: the interceptor recorded the error.
            }
        } finally {
            server.shutdown()
        }
    }

    /** Fixture for a failed request: no response code, error recorded. */
    private fun captureError(path: String) {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            // No connection retry: the socket dies before any response bytes,
            // so the interceptor records a transport error without re-arming
            // the mock server.
            val client = OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            val request = Request.Builder().url(server.url(path)).build()
            try {
                client.newCall(request).execute().use { it.body?.string() }
            } catch (e: IOException) {
                // Expected: the transport error is recorded by the interceptor.
            }
        } finally {
            server.shutdown()
        }
    }

    /** 9,999 direct-SQL metadata rows (ids start at 2, one row per index). */
    private fun bulkInsert(count: Int, startId: Long = 2) {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            db.beginTransaction()
            val base = System.currentTimeMillis() - 60_000L
            for (i in 0 until count) {
                val id = startId + i
                val body = if (i < 100) "BODY-MARKER-$i" else null
                db.execSQL(
                    "INSERT INTO transactions (id, requestDate, protocol, method, host, path, scheme, " +
                        "responseCode, tookMs, requestPayloadSize, responsePayloadSize, requestBody) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    arrayOf(
                        id.toString(),
                        (base + i).toString(),
                        "http/1.1",
                        "GET",
                        "bulk.invalid",
                        "/bulk/$i",
                        "http",
                        "200",
                        "12",
                        "10",
                        "256",
                        body,
                    ),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        db.close()
    }

    private fun deleteRowById(id: Long) {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            db.delete("transactions", "id = ?", arrayOf(id.toString()))
        } finally {
            db.close()
        }
    }

    private fun resetStorage() {
        val dbFile = File(context.noBackupFilesDir, "chuckest/$DB_NAME")
        // Main file plus every auxiliary file: a leftover WAL (committed
        // pages) would be replayed onto a freshly created main file and
        // resurrect the previous test's schema (orphan -wal + empty main db
        // = "table already exists").
        dbFile.delete()
        File(dbFile.parentFile, "$DB_NAME-journal").delete()
        File(dbFile.parentFile, "$DB_NAME-wal").delete()
        File(dbFile.parentFile, "$DB_NAME-shm").delete()
        File(context.noBackupFilesDir, "chuckest/$PAYLOAD_DIR").listFiles()?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------
    // UI plumbing (main-thread synchronization, click simulation)
    // ------------------------------------------------------------------

    private fun startListActivity(intent: Intent? = null): Activity {
        val old = listActivity
        main {
            val i = (intent ?: Intent(Intent.ACTION_VIEW).setClassName(context, LIST_ACTIVITY))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        }
        waitFor("list activity to start") { listActivity != null && listActivity !== old }
        return listActivity!!.also(::dismissSearchKeyboard)
    }

    private fun waitForNewListActivity(old: Activity): Activity {
        waitFor("new list activity after recreate") { listActivity != null && listActivity !== old }
        return listActivity!!.also(::dismissSearchKeyboard)
    }

    private fun dismissSearchKeyboard(activity: Activity) {
        main {
            val search = activity.findViewById<EditText>(R.id.chuckest_search)
            search.clearFocus()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(search.windowToken, 0)
        }
    }

    private fun launchDetail(source: Activity, id: Long?): Activity {
        val old = detailActivity
        main {
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context, DETAIL_ACTIVITY)
            if (id != null) intent.putExtra(EXTRA_TRANSACTION_ID, id)
            source.startActivity(intent)
        }
        return waitForDetailActivity(old)
    }

    private fun waitForDetailActivity(old: Activity?): Activity {
        waitFor("detail activity to start") { detailActivity != null && detailActivity !== old }
        return detailActivity!!
    }

    private fun setQuery(activity: Activity, query: String) {
        main {
            val search = activity.findViewById<EditText>(R.id.chuckest_search)
            search.setText(query)
            // Small API 21 CI emulators can leave the software keyboard open
            // after the programmatic text update and collapse the list to
            // zero height. Filtering is the behavior under test, so dismiss
            // the IME before waiting for the visible rows to settle.
            search.clearFocus()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(search.windowToken, 0)
        }
    }

    private fun click(activity: Activity, viewId: Int) {
        main { activity.findViewById<Button>(viewId).performClick() }
    }

    private fun clickRow(activity: Activity, index: Int) {
        main {
            val list = activity.findViewById<ListView>(R.id.chuckest_list)
            val child = list.getChildAt(index) ?: return@main
            list.performItemClick(child, index, list.adapter.getItemId(index))
        }
    }

    private fun longClickRow(activity: Activity, index: Int) {
        // AdapterView's item long-click entry point is protected; the public
        // listener registered by the activity is the same code path the
        // framework invokes after a real long press.
        main {
            val list = activity.findViewById<ListView>(R.id.chuckest_list)
            val child = list.getChildAt(index) ?: return@main
            val listener = list.onItemLongClickListener ?: return@main
            listener.onItemLongClick(list, child, index, list.adapter.getItemId(index))
        }
    }

    private fun adapterCount(activity: Activity): Int =
        mainState { activity.findViewById<ListView>(R.id.chuckest_list).adapter.count }

    private fun visibleRowPaths(activity: Activity): List<String> =
        mainState {
            val list = activity.findViewById<ListView>(R.id.chuckest_list)
            buildList {
                for (i in 0 until list.childCount) {
                    add(list.getChildAt(i).findViewById<TextView>(R.id.chuckest_row_path).text.toString())
                }
            }
        }

    /**
     * Waits until the visible row Views settle to exactly [expected] (each
     * marker contained in exactly one row path, and no extra rows visible).
     * The adapter count updates synchronously on data change, but row Views
     * rebind only on the next layout pass — count-only waits can observe
     * recycled children still showing the previous filter's content.
     */
    private fun waitVisibleRows(activity: Activity, name: String, expected: List<String>) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var paths: List<String> = emptyList()
        while (System.currentTimeMillis() < deadline) {
            paths = visibleRowPaths(activity)
            if (paths.size == expected.size &&
                paths.all { p -> expected.any { e -> p.contains(e) } } &&
                expected.all { e -> paths.any { p -> p.contains(e) } }
            ) {
                return
            }
            Thread.sleep(POLL_MS)
        }
        fail(
            "timed out waiting for: $name; visible=$paths; expected=$expected;" +
                " adapterCount=${mainState { activity.findViewById<ListView>(R.id.chuckest_list).adapter.count }}" +
                " ${dumpListGeometry(activity)}",
        )
    }

    private fun dumpListGeometry(activity: Activity): String = mainState {
        val list = activity.findViewById<ListView>(R.id.chuckest_list)
        val frame = list.parent as android.view.ViewGroup
        val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        val parts = mutableListOf(
            "list=${list.width}x${list.height} childCount=${list.childCount}",
            "window=${activity.window.decorView.width}x${activity.window.decorView.height}",
            "frame=${frame.width}x${frame.height}",
        )
        val root = content.getChildAt(0) as? android.view.ViewGroup
        if (root != null) {
            parts += "root=${root.width}x${root.height} children=${root.childCount}"
            for (i in 0 until root.childCount) {
                val c = root.getChildAt(i)
                parts += "rootChild[$i]=id=${c.id} (${c.width}x${c.height}) " +
                    "vis=${if (c.visibility == android.view.View.VISIBLE) "V" else "G"}"
            }
        }
        for (i in 0 until frame.childCount) {
            val c = frame.getChildAt(i)
            parts += "frameChild[$i]=id=${c.id} (${c.width}x${c.height}) vis=${if (c.visibility == android.view.View.VISIBLE) "V" else "G"}"
        }
        for (i in 0 until list.childCount) {
            val c = list.getChildAt(i)
            parts += "child[$i]=(${c.top},${c.bottom}) h=${c.height} " +
                c.findViewById<TextView>(R.id.chuckest_row_path).text
        }
        parts.joinToString(" | ")
    }

    private fun rowFor(activity: Activity, marker: String): RowInfo =
        mainState {
            val list = activity.findViewById<ListView>(R.id.chuckest_list)
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                val path = child.findViewById<TextView>(R.id.chuckest_row_path).text.toString()
                if (path.contains(marker)) {
                    val codeView = child.findViewById<TextView>(R.id.chuckest_row_code)
                    val background = child.background
                    return@mainState RowInfo(
                        path = path,
                        code = codeView.text.toString(),
                        codeColor = codeView.currentTextColor,
                        duration = child.findViewById<TextView>(R.id.chuckest_row_duration).text.toString(),
                        size = child.findViewById<TextView>(R.id.chuckest_row_size).text.toString(),
                        graphqlText = child.findViewById<TextView>(R.id.chuckest_row_graphql).text.toString(),
                        selected = background is ColorDrawable && background.color == COLOR_SELECTED_BG,
                    )
                }
            }
            throw AssertionError("row containing '$marker' not visible")
        }

    private fun rowFullText(activity: Activity, marker: String): String =
        mainState {
            val list = activity.findViewById<ListView>(R.id.chuckest_list)
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                val path = child.findViewById<TextView>(R.id.chuckest_row_path).text.toString()
                if (path.contains(marker)) {
                    return@mainState collectText(child)
                }
            }
            throw AssertionError("row containing '$marker' not visible")
        }

    private fun collectText(view: View): String = buildString {
        if (view is TextView) {
            append(view.text)
            append('\n')
        }
        if (view is ViewGroup) {
            for (j in 0 until view.childCount) {
                append(collectText(view.getChildAt(j)))
            }
        }
    }

    private fun emptyStateText(activity: Activity): String? =
        mainState {
            val empty = activity.findViewById<TextView>(R.id.chuckest_empty)
            if (empty.visibility == View.VISIBLE) empty.text.toString() else null
        }

    private fun errorTextOf(activity: Activity): String? =
        mainState {
            val error = activity.findViewById<View>(R.id.chuckest_error)
            if (error.visibility == View.VISIBLE) {
                activity.findViewById<TextView>(R.id.chuckest_error_text).text.toString()
            } else {
                null
            }
        }

    private fun deleteButtonState(activity: Activity): Pair<Boolean, String> =
        mainState {
            val button = activity.findViewById<Button>(R.id.chuckest_delete_selected)
            button.isEnabled to button.text.toString()
        }

    private fun confirmVisible(activity: Activity): Boolean =
        mainState { activity.findViewById<View>(R.id.chuckest_confirm).visibility == View.VISIBLE }

    private fun confirmMessage(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_confirm_message).text.toString() }

    private fun searchQueryOf(activity: Activity): String =
        mainState { activity.findViewById<EditText>(R.id.chuckest_search).text.toString() }

    private fun titleText(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_detail_title).text.toString() }

    private fun clickTab(activity: Activity, viewId: Int) {
        main { activity.findViewById<Button>(viewId).performClick() }
    }

    private fun overviewValue(activity: Activity, viewId: Int): String =
        mainState {
            val view = activity.findViewById<TextView>(viewId)
            if (view.visibility == View.VISIBLE) view.text.toString() else ""
        }

    /** Visible row text of a payload ListView (chunked body lines settle on layout passes). */
    private fun payloadText(activity: Activity, viewId: Int): String =
        mainState {
            val list = activity.findViewById<ListView>(viewId)
            buildString {
                for (i in 0 until list.childCount) {
                    val child = list.getChildAt(i)
                    if (child is TextView) {
                        append(child.text)
                        append('\n')
                    }
                }
            }
        }

    private fun saveScreenshot(activity: Activity, name: String) {
        main {
            val decor = activity.window.decorView
            if (decor.width == 0 || decor.height == 0) return@main
            val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            decor.draw(Canvas(bitmap))
            File(context.filesDir, "p12-$name.png").let { file ->
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            bitmap.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Storage polling (direct SQL against the same file the store writes)
    // ------------------------------------------------------------------

    private fun awaitRowCount(expected: Int, where: String = "1 = 1", vararg args: String, timeoutMs: Long = TIMEOUT_MS) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = -1
        while (System.currentTimeMillis() < deadline) {
            last = rowCount(where, *args)
            if (last == expected) return
            Thread.sleep(POLL_MS)
        }
        fail("expected $expected rows (WHERE $where), last count $last")
    }

    private fun rowCount(where: String, vararg args: String): Int {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            db.rawQuery("SELECT COUNT(*) FROM transactions WHERE $where", args).use {
                return if (it.moveToFirst()) it.getInt(0) else 0
            }
        } catch (e: Throwable) {
            return 0 // schema not created yet
        } finally {
            db.close()
        }
    }

    private fun rowIdFor(path: String): Long {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            val id: Long? = db.rawQuery("SELECT id FROM transactions WHERE path = ?", arrayOf(path)).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            return requireNotNull(id) { "no row with path $path" }
        } finally {
            db.close()
        }
    }

    private fun <T> mainState(block: () -> T): T {
        val latch = CountDownLatch(1)
        val result = arrayOfNulls<Any?>(1)
        mainHandler.post {
            try {
                result[0] = block()
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(10, TimeUnit.SECONDS)) { "main-thread task timed out" }
        @Suppress("UNCHECKED_CAST")
        return result[0] as T
    }

    private fun main(block: () -> Unit) {
        mainState { block() }
    }

    private fun waitFor(name: String, timeoutMs: Long = TIMEOUT_MS, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(POLL_MS)
        }
        fail("timed out waiting for: $name")
    }

    private data class RowInfo(
        val path: String,
        val code: String,
        val codeColor: Int,
        val duration: String,
        val size: String,
        val graphqlText: String,
        val selected: Boolean,
    )

    private companion object {
        const val DB_NAME = "chuckest.db"
        val CORRUPT_BYTES = "not a sqlite database".encodeToByteArray()
        const val PAYLOAD_DIR = "chuckest_payloads"
        const val LIST_ACTIVITY = "dev.chuckest.internal.ui.MainActivity"
        const val DETAIL_ACTIVITY = "dev.chuckest.internal.ui.TransactionDetailsActivity"
        const val EXTRA_TRANSACTION_ID = "dev.chuckest.transaction_id"
        // Must match TransactionListActivity's saved-state keys.
        const val KEY_QUERY = "chuckest.list.query"
        const val KEY_SELECTED_IDS = "chuckest.list.selectedIds"
        const val POLL_MS = 50L
        const val TIMEOUT_MS = 20_000L
        // Must match TransactionListAdapter status colors (F032 distinct states).
        const val COLOR_OK = 0xFF212121.toInt()
        const val COLOR_4XX = 0xFFEF6C00.toInt()
        const val COLOR_5XX = 0xFFE65100.toInt()
        const val COLOR_ERROR = 0xFFC62828.toInt()
        const val COLOR_SELECTED_BG = 0x1F2196F3.toInt()
    }
}
