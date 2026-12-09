package dev.chuckest

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * device tests for body search (F041/F042): literal + case-insensitive
 * matching, per-tab counters, cyclic previous/next navigation, active-match
 * highlight, span separation (search spans never remove JSON syntax colors).
 */
@RunWith(AndroidJUnit4::class)
class BodySearchUiTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var collector: ChuckestCollector

    @Volatile
    private var detailActivity: Activity? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) {
            if (activity.javaClass.name == DETAIL_ACTIVITY) detailActivity = activity
        }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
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
        main { detailActivity?.finish() }
        app.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        collector.close()
    }

    // ------------------------------------------------------------------
    // F041: literal search, counters, case behavior
    // ------------------------------------------------------------------

    @Test
    fun searchCountsMatchesAndCounterFormat() {
        capture(
            "POST",
            "/search/count",
            requestBody = """{"name":"alice","friend":"alice","note":"alice"}""",
        )
        awaitRowCount(1, "path = ?", "/search/count")
        val detail = launchDetail(rowIdFor("/search/count"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }

        // Request tab: search strip visible because the body renders.
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("\"name\": \"alice\"")
        }
        assertTrue("search bar visible for text body", searchBarVisible(detail, R.id.chuckest_search_request_bar))

        // Literal case-insensitive: "ALICE" matches the 3 occurrences.
        setSearchText(detail, R.id.chuckest_search_request_input, "ALICE")
        waitFor("counter shows 1 / 3") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 3" }
        assertEquals("1 / 3", counterText(detail, R.id.chuckest_search_request_counter))

        // Underline spans mark the visible matches (search highlight active).
        waitFor("search underline spans present") { anyUnderlineSpan(detail, R.id.chuckest_request_payload) }

        // Next wraps 1->2->3->1.
        clickSearchNav(detail, R.id.chuckest_search_request_next)
        waitFor("counter 2 / 3") { counterText(detail, R.id.chuckest_search_request_counter) == "2 / 3" }
        clickSearchNav(detail, R.id.chuckest_search_request_next)
        waitFor("counter 3 / 3") { counterText(detail, R.id.chuckest_search_request_counter) == "3 / 3" }
        clickSearchNav(detail, R.id.chuckest_search_request_next)
        waitFor("counter wraps to 1 / 3") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 3" }
        saveScreenshot(detail, "search-count")
    }

    @Test
    fun searchPreviousWrapsBackward() {
        capture("POST", "/search/prev", requestBody = """{"a":"x","b":"x","c":"x"}""")
        awaitRowCount(1, "path = ?", "/search/prev")
        val detail = launchDetail(rowIdFor("/search/prev"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("\"a\": \"x\"")
        }
        setSearchText(detail, R.id.chuckest_search_request_input, "\"x\"")
        waitFor("counter 1 / 3") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 3" }
        clickSearchNav(detail, R.id.chuckest_search_request_prev)
        waitFor("prev wraps to 3 / 3") { counterText(detail, R.id.chuckest_search_request_counter) == "3 / 3" }
        clickSearchNav(detail, R.id.chuckest_search_request_prev)
        waitFor("prev to 2 / 3") { counterText(detail, R.id.chuckest_search_request_counter) == "2 / 3" }
    }

    @Test
    fun searchLiteralSpecialCharsAndRegexMetacharacters() {
        capture(
            "POST",
            "/search/lit",
            requestBody = """{"expr":"a+b*c","plain":"abc"}""",
        )
        awaitRowCount(1, "path = ?", "/search/lit")
        val detail = launchDetail(rowIdFor("/search/lit"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("a+b*c")
        }

        // '+' and '*' are literal, not regex quantifiers.
        setSearchText(detail, R.id.chuckest_search_request_input, "a+b*c")
        waitFor("literal +* found") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 1" }

        // A regex that would match "abc" as wildcards must NOT match.
        setSearchText(detail, R.id.chuckest_search_request_input, "a.c")
        waitFor("a.c finds nothing") {
            counterText(detail, R.id.chuckest_search_request_counter).isEmpty()
        }
        assertFalse("no underline spans after zero matches", anyUnderlineSpan(detail, R.id.chuckest_request_payload))
    }

    @Test
    fun searchIsCaseInsensitiveForUnicode() {
        capture(
            "POST",
            "/search/uni",
            requestBody = """{"msg":"Привіт світе привіт"}""",
        )
        awaitRowCount(1, "path = ?", "/search/uni")
        val detail = launchDetail(rowIdFor("/search/uni"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("Привіт")
        }

        setSearchText(detail, R.id.chuckest_search_request_input, "ПРИВІТ")
        waitFor("unicode case-insensitive match") {
            counterText(detail, R.id.chuckest_search_request_counter) == "1 / 2"
        }
    }

    @Test
    fun shortQueryIsIgnoredAndZeroMatchesClearHighlights() {
        capture("POST", "/search/short", requestBody = """{"k":"v v v"}""")
        awaitRowCount(1, "path = ?", "/search/short")
        val detail = launchDetail(rowIdFor("/search/short"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("\"k\": \"v v v\"")
        }

        // Produce highlights first (non-overlapping: one "v v" occurrence).
        setSearchText(detail, R.id.chuckest_search_request_input, "v v")
        waitFor("counter 1 / 1") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 1" }
        assertTrue(anyUnderlineSpan(detail, R.id.chuckest_request_payload))

        // A 1-char query is ignored -> no highlights, counter hidden.
        setSearchText(detail, R.id.chuckest_search_request_input, "v")
        waitFor("short query ignored") { counterText(detail, R.id.chuckest_search_request_counter).isEmpty() }
        assertFalse("1-char query produces no highlights", anyUnderlineSpan(detail, R.id.chuckest_request_payload))

        // Zero matches clear highlights.
        setSearchText(detail, R.id.chuckest_search_request_input, "v v")
        waitFor("re-highlight") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 1" }
        setSearchText(detail, R.id.chuckest_search_request_input, "zzz")
        waitFor("zero matches hide counter") { counterText(detail, R.id.chuckest_search_request_counter).isEmpty() }
        assertFalse("zero matches leave no highlights", anyUnderlineSpan(detail, R.id.chuckest_request_payload))
    }

    // ------------------------------------------------------------------
    // F041: request/response searches never mix
    // ------------------------------------------------------------------

    @Test
    fun requestAndResponseSearchesAreIndependent() {
        capture(
            "POST",
            "/search/ind",
            requestBody = """{"req":"target req"}""",
            response = MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"resp":"target resp"}"""),
        )
        awaitRowCount(1, "path = ?", "/search/ind")
        val detail = launchDetail(rowIdFor("/search/ind"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }

        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("\"req\": \"target req\"")
        }
        setSearchText(detail, R.id.chuckest_search_request_input, "req")
        waitFor("request counter 1 / 2") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 2" }

        // Response tab must not see the request query.
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("response payload settled") {
            payloadText(detail, R.id.chuckest_response_payload).contains("target resp")
        }
        assertTrue("response counter hidden for own tab", counterText(detail, R.id.chuckest_search_response_counter).isEmpty())
        setSearchText(detail, R.id.chuckest_search_response_input, "resp")
        waitFor("response counter 1 / 2") { counterText(detail, R.id.chuckest_search_response_counter) == "1 / 2" }

        // Back to request: request search state is intact.
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request counter preserved") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 2" }
    }

    // ------------------------------------------------------------------
    // F042: active-match highlight + scrolling, syntax spans preserved
    // ------------------------------------------------------------------

    @Test
    fun searchKeepsJsonSyntaxSpansAndScrollsToMatch() {
        // 30 keys: the second match sits below the fold, so navigation must
        // actually scroll the list to the exact row (F042 offscreen item).
        val manyKeys = (1..30).joinToString(",") { "\"k$it\": \"needle\"" }
        capture(
            "POST",
            "/search/spans",
            requestBody = """{$manyKeys}""",
        )
        awaitRowCount(1, "path = ?", "/search/spans")
        // The capture writer can commit the terminal response just before its
        // listener notification is posted. Drain it before the detail screen
        // subscribes, so that late setup invalidation cannot reload the body
        // while this test advances the active search match.
        collector.close()
        main { }
        val detail = launchDetail(rowIdFor("/search/spans"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("\"k1\": \"needle\"")
        }

        // Before search: JSON syntax foreground spans exist on body lines.
        assertTrue("JSON syntax spans before search", anyForegroundColorSpan(detail, R.id.chuckest_request_payload))

        setSearchText(detail, R.id.chuckest_search_request_input, "needle")
        waitFor("counter 1 / 30") { counterText(detail, R.id.chuckest_search_request_counter) == "1 / 30" }

        // After search: syntax spans must survive alongside search underline.
        assertTrue("JSON syntax spans survive search", anyForegroundColorSpan(detail, R.id.chuckest_request_payload))
        waitFor("search underlines visible matches") { anyUnderlineSpan(detail, R.id.chuckest_request_payload) }
        val highlighted = underlinedText(detail, R.id.chuckest_request_payload)
        assertEquals("search underlines the matched text only", setOf("needle"), highlighted.toSet())

        // Next scrolls to the second match (list selection moves past first row).
        clickSearchNav(detail, R.id.chuckest_search_request_next)
        waitFor("counter 2 / 30 after next") { counterText(detail, R.id.chuckest_search_request_counter) == "2 / 30" }
        waitFor("active match row visible after scroll") {
            detailTopVisibleRowHasUnderline(detail, R.id.chuckest_request_payload)
        }
    }

    @Test
    fun searchBarHiddenForEmptyAndBinaryBodies() {
        // Empty response body -> no search bar on the response tab.
        capture("GET", "/search/empty", response = MockResponse().setResponseCode(200).setBody(""))
        awaitRowCount(1, "path = ?", "/search/empty")
        var detail = launchDetail(rowIdFor("/search/empty"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("empty state") {
            payloadText(detail, R.id.chuckest_response_payload).contains(context.getString(R.string.chuckest_body_empty))
        }
        assertFalse("search bar hidden for empty body", searchBarVisible(detail, R.id.chuckest_search_response_bar))
        main { detail.finish() }

        // Binary (octet-stream) response -> omitted -> no search bar.
        val bytes = ByteArray(64) { i -> ((i * 7) % 256).toByte() }
        capture(
            "GET",
            "/search/bin",
            response = MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(okio.Buffer().write(bytes)),
        )
        awaitRowCount(1, "path = ?", "/search/bin")
        detail = launchDetail(rowIdFor("/search/bin"))
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("omitted state") {
            payloadText(detail, R.id.chuckest_response_payload).contains(context.getString(R.string.chuckest_body_omitted))
        }
        assertFalse("search bar hidden for binary body", searchBarVisible(detail, R.id.chuckest_search_response_bar))
    }

    // ------------------------------------------------------------------
    // Fixtures (mirrors TransactionDetailsUiTest)
    // ------------------------------------------------------------------

    private fun capture(
        method: String,
        path: String,
        requestBody: String? = null,
        requestMediaType: String = "application/json",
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
                        method(method, requestBody.toRequestBody(requestMediaType.toMediaType()))
                    } else if (method != "GET") {
                        method(method, null)
                    }
                }
                .build()
            client.newCall(request).execute().use { it.body?.string() }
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
        File(context.noBackupFilesDir, "chuckest/$PAYLOAD_DIR").listFiles()?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------
    // UI plumbing
    // ------------------------------------------------------------------

    private fun launchDetail(id: Long): Activity {
        val old = detailActivity
        main {
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context, DETAIL_ACTIVITY)
            intent.putExtra(EXTRA_TRANSACTION_ID, id)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        waitFor("detail activity to start") { detailActivity != null && detailActivity !== old }
        return detailActivity!!
    }

    private fun titleText(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_detail_title).text.toString() }

    private fun clickTab(activity: Activity, viewId: Int) {
        main { activity.findViewById<Button>(viewId).performClick() }
    }

    private fun setSearchText(activity: Activity, inputId: Int, text: String) {
        main { activity.findViewById<EditText>(inputId).setText(text) }
    }

    private fun clickSearchNav(activity: Activity, buttonId: Int) {
        main { activity.findViewById<Button>(buttonId).performClick() }
    }

    private fun searchBarVisible(activity: Activity, barId: Int): Boolean =
        mainState { activity.findViewById<View>(barId).visibility == View.VISIBLE }

    private fun counterText(activity: Activity, counterId: Int): String =
        mainState {
            val tv = activity.findViewById<TextView>(counterId)
            if (tv.visibility == View.VISIBLE) tv.text.toString() else ""
        }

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

    private fun anyUnderlineSpan(activity: Activity, viewId: Int): Boolean =
        underlinedText(activity, viewId).isNotEmpty()

    private fun underlinedText(activity: Activity, viewId: Int): List<String> =
        mainState {
            val list = activity.findViewById<ListView>(viewId)
            buildList {
                for (i in 0 until list.childCount) {
                    val spanned = (list.getChildAt(i) as? TextView)?.text as? Spanned ?: continue
                    for (span in spanned.getSpans(0, spanned.length, UnderlineSpan::class.java)) {
                        add(spanned.subSequence(spanned.getSpanStart(span), spanned.getSpanEnd(span)).toString())
                    }
                }
            }
        }

    private fun anyForegroundColorSpan(activity: Activity, viewId: Int): Boolean =
        mainState {
            val list = activity.findViewById<ListView>(viewId)
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                if (child is TextView && child.text is Spanned) {
                    val spanned = child.text as Spanned
                    if (spanned.getSpans(0, spanned.length, ForegroundColorSpan::class.java).isNotEmpty()) {
                        return@mainState true
                    }
                }
            }
            false
        }

    private fun detailTopVisibleRowHasUnderline(activity: Activity, viewId: Int): Boolean =
        mainState {
            val list = activity.findViewById<ListView>(viewId)
            if (list.childCount == 0) return@mainState false
            val first = list.getChildAt(0)
            if (first is TextView && first.text is Spanned) {
                val spanned = first.text as Spanned
                spanned.getSpans(0, spanned.length, UnderlineSpan::class.java).isNotEmpty()
            } else {
                false
            }
        }

    private fun saveScreenshot(activity: Activity, name: String) {
        main {
            val decor = activity.window.decorView
            if (decor.width == 0 || decor.height == 0) return@main
            val bitmap = android.graphics.Bitmap.createBitmap(decor.width, decor.height, android.graphics.Bitmap.Config.ARGB_8888)
            decor.draw(android.graphics.Canvas(bitmap))
            File(context.filesDir, "p14-$name.png").let { file ->
                java.io.FileOutputStream(file).use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            bitmap.recycle()
        }
    }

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
            return 0
        } finally {
            db.close()
        }
    }

    private fun rowIdFor(path: String): Long {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            val id: Long? = db.rawQuery(
                "SELECT id FROM transactions WHERE path = ? ORDER BY id LIMIT 1",
                arrayOf(path),
            ).use {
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

    private companion object {
        const val DB_NAME = "chuckest.db"
        const val PAYLOAD_DIR = "chuckest_payloads"
        const val DETAIL_ACTIVITY = "dev.chuckest.internal.ui.TransactionDetailsActivity"
        const val EXTRA_TRANSACTION_ID = "dev.chuckest.transaction_id"
        const val POLL_MS = 50L
        const val TIMEOUT_MS = 20_000L
    }
}
