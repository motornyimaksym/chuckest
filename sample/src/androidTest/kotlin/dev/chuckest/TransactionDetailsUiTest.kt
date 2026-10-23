package dev.chuckest

import android.app.Activity
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageView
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
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * device tests for the transaction details screen (F035-F037, F040, F043).
 *
 * Fixture strategy (mirrors TransactionListUiTest):
 * - rows are seeded through the public capture path: an [OkHttpClient] with
 * [ChuckestInterceptor] + a per-test [ChuckestCollector] against a local
 * MockWebServer, so invalidation, redaction and payload capture run for real;
 * - the image row is inserted with direct SQL (the capture pipeline does not
 * populate responseImage; it is a stored blob column owned by the schema);
 * - the details screen is launched by its pinned component name
 * `dev.chuckest.internal.ui.TransactionDetailsActivity` with the
 * `dev.chuckest.transaction_id` extra (F047 navigation contract);
 * - every test starts from a deleted `chuckest.db` file so state is fully
 * deterministic (SQLite recreates the schema on next open).
 *
 * Note: the in-process remembered tab (F036) is process-global, so tests that
 * assert an initial tab always navigate explicitly instead of relying on it.
 */
@RunWith(AndroidJUnit4::class)
class TransactionDetailsUiTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var collector: ChuckestCollector

    @Volatile
    private var detailActivity: Activity? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        }

        override fun onActivityStarted(activity: Activity) {
        }

        override fun onActivityResumed(activity: Activity) {
            if (activity.javaClass.name == DETAIL_ACTIVITY) detailActivity = activity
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
        main { detailActivity?.finish() }
        app.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        // Release the collector's store (and its WAL) so the next test's
        // fresh file starts from a clean slate; the close is idempotent.
        collector.close()
    }

    // ------------------------------------------------------------------
    // F035: three tabs with metadata, headers, body and states
    // ------------------------------------------------------------------

    @Test
    fun tabsShowOverviewRequestAndResponse() {
        capture(
            "POST",
            "/tab/one",
            requestBody = """{"a":1,"b":["x","y"]}""",
            headers = mapOf("X-Custom" to "hello"),
            response = MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"c":2}"""),
        )
        awaitRowCount(1, "path = ?", "/tab/one")
        val detail = launchDetail(rowIdFor("/tab/one"))

        // Title leaves "Loading…" once the worker load has settled (F047).
        waitFor("detail title settled") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }
        assertTrue(
            "title shows method + path, got: ${titleText(detail)}",
            titleText(detail).contains("POST /tab/one"),
        )

        // Overview tab: metadata bound to the transaction ID.
        clickTab(detail, R.id.chuckest_tab_overview)
        waitFor("overview rows settled") {
            overviewValue(detail, R.id.chuckest_ov_method).isNotEmpty()
        }
        assertEquals("POST", overviewValue(detail, R.id.chuckest_ov_method))
        assertTrue(
            "overview URL keeps the captured path, got: ${overviewValue(detail, R.id.chuckest_ov_url)}",
            overviewValue(detail, R.id.chuckest_ov_url).contains("/tab/one"),
        )
        assertTrue(
            "status shows the response code, got: ${overviewValue(detail, R.id.chuckest_ov_status)}",
            overviewValue(detail, R.id.chuckest_ov_status).contains("200"),
        )
        assertEquals("No", overviewValue(detail, R.id.chuckest_ov_ssl))
        assertEquals("http/1.1", overviewValue(detail, R.id.chuckest_ov_protocol))
        assertTrue(overviewValue(detail, R.id.chuckest_ov_duration).contains("ms"))
        assertTabVisible(detail, overview = true, request = false, response = false)
        saveScreenshot(detail, "overview")

        // Request tab: headers + pretty-printed JSON body (F035/F038).
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("X-Custom: hello")
        }
        val reqText = payloadText(detail, R.id.chuckest_request_payload)
        assertTrue("request headers rendered", reqText.contains("X-Custom: hello"))
        assertTrue("JSON pretty-printed with 'key: value' spacing", reqText.contains("\"a\": 1"))
        assertTrue("JSON array pretty-printed", reqText.contains("\"b\": ["))
        assertTabVisible(detail, overview = false, request = true, response = false)
        saveScreenshot(detail, "request")

        // Response tab: pretty-printed JSON response body.
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("response payload settled") {
            payloadText(detail, R.id.chuckest_response_payload).contains("\"c\": 2")
        }
        assertTabVisible(detail, overview = false, request = false, response = true)
        saveScreenshot(detail, "response")
    }

    @Test
    fun pendingTransactionRefreshesInPlaceWhenResponseArrives() {
        // Slow response: the request row is committed before the response
        // bytes arrive, so the details screen has a real pending window.
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("slow-done-1234")
                    .throttleBody(4, 700, TimeUnit.MILLISECONDS),
            )
            val interceptor = ChuckestInterceptor.Builder(context).collector(collector).build()
            val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
            val request = Request.Builder().url(server.url("/slow/one")).build()
            val callThread = Thread {
                try {
                    client.newCall(request).execute().use { it.body?.string() }
                } catch (e: IOException) {
                    // transport error is fine here
                }
            }
            callThread.start()

            awaitRowCount(1, "path = ?", "/slow/one")
            val detail = launchDetail(rowIdFor("/slow/one"))
            waitFor("detail title settled (pending)") {
                titleText(detail) != context.getString(R.string.chuckest_loading)
            }

            // Pending state: overview "Pending", response tab "Response pending…",
            // copy actions disabled.
            clickTab(detail, R.id.chuckest_tab_overview)
            waitFor("overview pending status") {
                overviewValue(detail, R.id.chuckest_ov_status).contains("Pending")
            }
            clickTab(detail, R.id.chuckest_tab_response)
            waitFor("response pending state") {
                payloadText(detail, R.id.chuckest_response_payload)
                    .contains(context.getString(R.string.chuckest_response_pending))
            }
            assertFalse("raw copy disabled while pending", copyButtonEnabled(detail, R.id.chuckest_copy_response_raw))
            assertFalse("formatted copy disabled while pending", copyButtonEnabled(detail, R.id.chuckest_copy_response_formatted))
            assertFalse("headers copy disabled while pending", copyButtonEnabled(detail, R.id.chuckest_copy_response_headers))

            // Response completes -> collector invalidation -> in-place refresh
            // (no manual reload, no activity restart).
            callThread.join(TIMEOUT_MS)
            waitFor("pending -> complete refresh (status 200)") {
                overviewValue(detail, R.id.chuckest_ov_status).contains("200")
            }
            clickTab(detail, R.id.chuckest_tab_response)
            waitFor("response body after in-place refresh") {
                payloadText(detail, R.id.chuckest_response_payload).contains("slow-done-1234")
            }
            saveScreenshot(detail, "pending-refresh")
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun failedTransactionShowsFailedStates() {
        captureError("/fail/one")
        awaitRowCount(1, "path = ?", "/fail/one")
        val detail = launchDetail(rowIdFor("/fail/one"))
        waitFor("detail title settled (failed)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }

        clickTab(detail, R.id.chuckest_tab_overview)
        waitFor("overview failed status") {
            overviewValue(detail, R.id.chuckest_ov_status).startsWith("Failed")
        }
        assertTrue(
            "error row shown in overview, got: ${overviewValue(detail, R.id.chuckest_ov_error)}",
            overviewValue(detail, R.id.chuckest_ov_error).isNotBlank(),
        )
        saveScreenshot(detail, "failed-overview")

        // Response tab: "Request failed" status, copy actions disabled.
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("response failed state") {
            payloadText(detail, R.id.chuckest_response_payload)
                .contains(context.getString(R.string.chuckest_response_failed))
        }
        assertFalse(copyButtonEnabled(detail, R.id.chuckest_copy_response_raw))
        assertFalse(copyButtonEnabled(detail, R.id.chuckest_copy_response_formatted))

        // Request tab: "Request failed" status line, request data still shown.
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request failed status") {
            requestStatusText(detail).contains(context.getString(R.string.chuckest_response_failed))
        }
        saveScreenshot(detail, "failed-request")
    }

    @Test
    fun emptyBodyShowsDedicatedEmptyState() {
        capture(
            "GET",
            "/empty/one",
            response = MockResponse().setResponseCode(200).setBody(""),
        )
        awaitRowCount(1, "path = ?", "/empty/one")
        val detail = launchDetail(rowIdFor("/empty/one"))
        waitFor("detail title settled (empty)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }

        // No body is not a transport error: status is 200, not Failed.
        clickTab(detail, R.id.chuckest_tab_overview)
        waitFor("overview status 200") {
            overviewValue(detail, R.id.chuckest_ov_status).contains("200")
        }

        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("response empty state") {
            payloadText(detail, R.id.chuckest_response_payload)
                .contains(context.getString(R.string.chuckest_body_empty))
        }
        assertFalse("raw copy disabled for empty body", copyButtonEnabled(detail, R.id.chuckest_copy_response_raw))
        assertFalse("formatted copy disabled for empty body", copyButtonEnabled(detail, R.id.chuckest_copy_response_formatted))

        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request empty state") {
            payloadText(detail, R.id.chuckest_request_payload)
                .contains(context.getString(R.string.chuckest_body_empty))
        }
        saveScreenshot(detail, "empty-body")
    }

    @Test
    fun binaryBodyShowsOmittedState() {
        val bytes = ByteArray(64) { i -> ((i * 7) % 256).toByte() } // first byte is 0x00
        capture(
            "GET",
            "/bin/one",
            response = MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(bytes)),
        )
        awaitRowCount(1, "path = ?", "/bin/one")
        val detail = launchDetail(rowIdFor("/bin/one"))
        waitFor("detail title settled (binary)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }

        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("response omitted state") {
            payloadText(detail, R.id.chuckest_response_payload)
                .contains(context.getString(R.string.chuckest_body_omitted))
        }
        assertFalse("raw copy disabled for binary body", copyButtonEnabled(detail, R.id.chuckest_copy_response_raw))
        assertFalse("formatted copy disabled for binary body", copyButtonEnabled(detail, R.id.chuckest_copy_response_formatted))
        saveScreenshot(detail, "binary-omitted")
    }

    @Test
    fun truncatedBodyShowsMarkerAndRawCopyKeepsTruncatedText() {
        // Small budget: the captured text is cut at 100 chars + truncation marker.
        capture(
            "GET",
            "/trunc/one",
            maxContentLength = 100L,
            response = MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/plain")
                .setBody("T".repeat(150)),
        )
        awaitRowCount(1, "path = ?", "/trunc/one")
        val detail = launchDetail(rowIdFor("/trunc/one"))
        waitFor("detail title settled (truncated)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }

        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("truncation marker rendered") {
            payloadText(detail, R.id.chuckest_response_payload).contains("--- Content truncated ---")
        }

        // Raw copy is the stored (truncated) text, not the full 150-char body.
        clickCopy(detail, R.id.chuckest_copy_response_raw)
        waitFor("raw copy on clipboard") { clipText() != null }
        val copied = clipText()!!
        assertEquals(
            "raw copy = first 100 chars + truncation marker",
            "T".repeat(100) + "\n\n--- Content truncated ---",
            copied,
        )
        saveScreenshot(detail, "truncated")
    }

    @Test
    fun imageTransactionShowsDecodedImage() {
        // One real capture creates the schema, then a row with a PNG blob is
        // inserted directly (responseImage is a stored BLOB column, F035).
        capture("GET", "/img/seed")
        awaitRowCount(1, "path = ?", "/img/seed")
        insertImageRow(99L, makePng())

        val detail = launchDetail(99L)
        waitFor("detail title settled (image)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("image item materialized in payload list") {
            firstPayloadItemIsImage(detail, R.id.chuckest_response_payload)
        }
        assertEquals(
            "response payload is exactly one image item (no body, no headers)",
            1,
            payloadAdapterCount(detail, R.id.chuckest_response_payload),
        )
        saveScreenshot(detail, "image")
    }

    // ------------------------------------------------------------------
    // F036: in-process remembered tab
    // ------------------------------------------------------------------

    @Test
    fun rememberedTabSurvivesNavigationAndRecreation() {
        capture("GET", "/memo/a")
        capture("GET", "/memo/b")
        awaitRowCount(2)

        val detailA = launchDetail(rowIdFor("/memo/a"))
        waitFor("detail A settled") {
            titleText(detailA) != context.getString(R.string.chuckest_loading)
        }
        clickTab(detailA, R.id.chuckest_tab_response)
        assertTabVisible(detailA, overview = false, request = false, response = true)
        main { detailA.finish() }

        // Opening B must restore the last selected tab (in-process state).
        val detailB = launchDetail(rowIdFor("/memo/b"))
        waitFor("detail B settled") {
            titleText(detailB) != context.getString(R.string.chuckest_loading)
        }
        assertTabVisible(detailB, overview = false, request = false, response = true)
        saveScreenshot(detailB, "remembered-tab")

        // Android recreation must restore the selected tab as well.
        clickTab(detailB, R.id.chuckest_tab_request)
        assertTabVisible(detailB, overview = false, request = true, response = false)
        main { detailB.recreate() }
        val detailB2 = waitForNewDetailActivity(detailB)
        waitFor("detail B2 settled after recreation") {
            titleText(detailB2) != context.getString(R.string.chuckest_loading)
        }
        assertTabVisible(detailB2, overview = false, request = true, response = false)
        saveScreenshot(detailB2, "remembered-tab-recreate")
    }

    // ------------------------------------------------------------------
    // F037: encoded/decoded URL toggle + mode-consistent form body
    // ------------------------------------------------------------------

    @Test
    fun urlToggleSwitchesTitleOverviewAndFormBody() {
        // Non-ASCII path: the stored (decoded) URL and the re-encoded form
        // differ, so the toggle must be visible.
        capture(
            "POST",
            "/form/%D1%86?x=1",
            requestBody = "a=1&b=two+words",
            requestMediaType = "application/x-www-form-urlencoded",
            response = MockResponse().setResponseCode(200).setBody("ok"),
        )
        awaitRowCount(1, "path LIKE ?", "%/form/%")
        val id = rowIdByPathLike("/form/")
        val detail = launchDetail(id)
        waitFor("detail settled (toggle)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }

        assertTrue("toggle visible when forms differ", urlToggleVisible(detail))
        // Decoded (default) mode: decoded path + decoded form body.
        assertTrue(
            "decoded title, got: ${titleText(detail)}",
            titleText(detail).contains("/form/ц"),
        )
        assertTrue(
            "decoded overview URL, got: ${overviewValue(detail, R.id.chuckest_ov_url)}",
            overviewValue(detail, R.id.chuckest_ov_url).contains("/form/ц"),
        )
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("decoded form body rendered") {
            payloadText(detail, R.id.chuckest_request_payload).contains("b: two words")
        }
        val decodedBody = payloadText(detail, R.id.chuckest_request_payload)
        assertTrue("form key: value formatting", decodedBody.contains("a: 1"))
        assertFalse("decoded mode hides the raw '+' encoding", decodedBody.contains("two+words"))
        saveScreenshot(detail, "url-decoded")

        // Encoded mode: percent-encoded path in title/overview, raw form body.
        main { detail.findViewById<Button>(R.id.chuckest_url_toggle).performClick() }
        waitFor("encoded title") { titleText(detail).contains("%D1%86") }
        assertTrue("encoded title, got: ${titleText(detail)}", titleText(detail).contains("POST /form/%D1%86?x=1"))
        assertTrue(
            "encoded overview URL, got: ${overviewValue(detail, R.id.chuckest_ov_url)}",
            overviewValue(detail, R.id.chuckest_ov_url).contains("/form/%D1%86?x=1"),
        )
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("encoded form body rendered (raw)") {
            payloadText(detail, R.id.chuckest_request_payload).contains("a=1&b=two+words")
        }
        saveScreenshot(detail, "url-encoded")

        // Toggle back: decoded forms are restored.
        main { detail.findViewById<Button>(R.id.chuckest_url_toggle).performClick() }
        waitFor("back to decoded title") { titleText(detail).contains("/form/ц") }
        assertTrue(
            "decoded overview URL restored, got: ${overviewValue(detail, R.id.chuckest_ov_url)}",
            overviewValue(detail, R.id.chuckest_ov_url).contains("/form/ц"),
        )
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("decoded form body restored") {
            payloadText(detail, R.id.chuckest_request_payload).contains("b: two words")
        }
    }

    @Test
    fun urlToggleHiddenForPlainUrl() {
        capture("GET", "/plain/one")
        awaitRowCount(1, "path = ?", "/plain/one")
        val detail = launchDetail(rowIdFor("/plain/one"))
        waitFor("detail settled (plain url)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }
        assertFalse(
            "toggle hidden when encoded/decoded forms are identical",
            urlToggleVisible(detail),
        )
    }

    // ------------------------------------------------------------------
    // F040: raw/formatted copy + plain clipboard without secrets
    // ------------------------------------------------------------------

    @Test
    fun copyRawAndFormattedAreSeparatePlainText() {
        capture(
            "POST",
            "/copy/one",
            requestBody = """{"a":1,"b":[1,2]}""",
            headers = mapOf("X-Custom" to "hello"),
            response = MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"r":[1,2,3]}"""),
        )
        awaitRowCount(1, "path = ?", "/copy/one")
        val detail = launchDetail(rowIdFor("/copy/one"))
        waitFor("detail settled (copy)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }

        // Request: raw copy must be the unformatted wire text.
        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("request payload settled") {
            payloadText(detail, R.id.chuckest_request_payload).contains("\"a\": 1")
        }
        clickCopy(detail, R.id.chuckest_copy_request_raw)
        waitFor("request raw on clipboard") { clipText() == """{"a":1,"b":[1,2]}""" }
        val rawReq = clipText()!!
        assertEquals("""{"a":1,"b":[1,2]}""", rawReq)
        assertTrue("clipboard text is a plain String (no spans)", rawReq is String)

        // Request: formatted copy is the pretty-printed JSON, not the raw.
        clickCopy(detail, R.id.chuckest_copy_request_formatted)
        waitFor("request formatted on clipboard") {
            clipText() != null && clipText()!!.contains("\"a\": 1")
        }
        val fmtReq = clipText()!!
        assertFalse("formatted copy must differ from raw", fmtReq == rawReq)
        assertTrue("formatted copy is pretty-printed", fmtReq.contains("\n  \"a\": 1,\n"))
        assertTrue("clipboard text is a plain String (no spans)", fmtReq is String)

        // Request headers: plain text, wire format "Name: Value".
        clickCopy(detail, R.id.chuckest_copy_request_headers)
        waitFor("request headers on clipboard") {
            clipText() != null && clipText()!!.contains("X-Custom: hello")
        }
        val headersReq = clipText()!!
        assertTrue("headers keep wire 'Name: Value' format", headersReq.contains("X-Custom: hello"))
        assertTrue("clipboard text is a plain String (no spans)", headersReq is String)

        // Response: raw and formatted copies are separate and exact.
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("response payload settled") {
            payloadText(detail, R.id.chuckest_response_payload).contains("\"r\": [")
        }
        clickCopy(detail, R.id.chuckest_copy_response_raw)
        waitFor("response raw on clipboard") { clipText() == """{"r":[1,2,3]}""" }
        assertEquals("""{"r":[1,2,3]}""", clipText()!!)

        clickCopy(detail, R.id.chuckest_copy_response_formatted)
        waitFor("response formatted on clipboard") {
            clipText() != null && clipText()!!.contains("\n  \"r\": [\n")
        }
        assertTrue("response formatted copy is pretty-printed", clipText()!!.contains("\n    1,\n"))
        saveScreenshot(detail, "copy")
    }

    @Test
    fun redactedHeaderIsMaskedInClipboardAndUi() {
        capture(
            "POST",
            "/copy/redact",
            requestBody = "x=1",
            requestMediaType = "application/x-www-form-urlencoded",
            headers = mapOf("X-Secret" to "topsecret-42"),
            redaction = listOf("X-Secret"),
        )
        awaitRowCount(1, "path = ?", "/copy/redact")
        val detail = launchDetail(rowIdFor("/copy/redact"))
        waitFor("detail settled (redact)") {
            titleText(detail) != context.getString(R.string.chuckest_loading)
        }

        clickTab(detail, R.id.chuckest_tab_request)
        waitFor("redacted header rendered in UI") {
            payloadText(detail, R.id.chuckest_request_payload).contains("X-Secret: **")
        }
        val uiText = payloadText(detail, R.id.chuckest_request_payload)
        assertFalse("secret value must not render in the UI", uiText.contains("topsecret-42"))

        clickCopy(detail, R.id.chuckest_copy_request_headers)
        waitFor("redacted headers on clipboard") {
            clipText() != null && clipText()!!.contains("X-Secret: **")
        }
        val copied = clipText()!!
        assertFalse("secret value must not reach the clipboard", copied.contains("topsecret-42"))
        assertTrue("clipboard text is a plain String (no spans)", copied is String)
    }

    // ------------------------------------------------------------------
    // F043: long-line chunking (499/500/501, surrogate boundary)
    // ------------------------------------------------------------------

    @Test
    fun bodyLinesNearThresholdAreChunkedWithoutCharacterLoss() {
        capture("GET", "/chunk/499", response = MockResponse().setResponseCode(200).setBody("a".repeat(499)))
        capture("GET", "/chunk/500", response = MockResponse().setResponseCode(200).setBody("a".repeat(500)))
        capture("GET", "/chunk/501", response = MockResponse().setResponseCode(200).setBody("a".repeat(501)))
        capture("GET", "/chunk/surrogate", response = MockResponse().setResponseCode(200).setBody("a".repeat(499) + "😀" + "b"))
        awaitRowCount(4)

        // 499 chars -> one display line.
        var detail = launchDetail(rowIdFor("/chunk/499"))
        waitFor("detail 499 settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("499 line rendered") {
            firstPayloadLineText(detail, R.id.chuckest_response_payload, 1) == "a".repeat(499)
        }
        assertEquals(2, payloadAdapterCount(detail, R.id.chuckest_response_payload))
        main { detail.finish() }

        // 500 chars -> still one display line (threshold is inclusive).
        detail = launchDetail(rowIdFor("/chunk/500"))
        waitFor("detail 500 settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("500 line rendered") {
            firstPayloadLineText(detail, R.id.chuckest_response_payload, 1) == "a".repeat(500)
        }
        assertEquals(2, payloadAdapterCount(detail, R.id.chuckest_response_payload))
        main { detail.finish() }

        // 501 chars -> cut into 500 + 1; no characters lost across the cut.
        detail = launchDetail(rowIdFor("/chunk/501"))
        waitFor("detail 501 settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("501 line 1 rendered") {
            firstPayloadLineText(detail, R.id.chuckest_response_payload, 1) == "a".repeat(500)
        }
        assertEquals(3, payloadAdapterCount(detail, R.id.chuckest_response_payload))
        val line2 = firstPayloadLineText(detail, R.id.chuckest_response_payload, 2)
        assertEquals("second chunk keeps the remainder", "a", line2)
        saveScreenshot(detail, "chunk-501")
        main { detail.finish() }

        // Surrogate pair exactly at the 500-char boundary must not be split.
        detail = launchDetail(rowIdFor("/chunk/surrogate"))
        waitFor("detail surrogate settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        clickTab(detail, R.id.chuckest_tab_response)
        waitFor("surrogate line 1 rendered") {
            firstPayloadLineText(detail, R.id.chuckest_response_payload, 1) == "a".repeat(499)
        }
        waitFor("surrogate line 2 keeps the pair whole") {
            firstPayloadLineText(detail, R.id.chuckest_response_payload, 2) == "😀b"
        }
        assertEquals(3, payloadAdapterCount(detail, R.id.chuckest_response_payload))
        saveScreenshot(detail, "chunk-surrogate")
    }

    @Test
    fun longSingleLineJsonIsChunkedAndFullyCopyable() {
        // 250k-char single-line JSON body (T-F043). Budget raised above the
        // default 250k so the capture is not truncated.
        val body = """{"data":"""" + "z".repeat(249_989) + """"}"""
        assertEquals(250_000, body.length)
        capture(
            "GET",
            "/big/one",
            maxContentLength = 300_000L,
            response = MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
        awaitRowCount(1, "path = ?", "/big/one")
        val detail = launchDetail(rowIdFor("/big/one"))
        waitFor("detail big settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }

        clickTab(detail, R.id.chuckest_tab_response)
        // Pretty output is "{", one ~250000-char line (≈500 chunks of 500),
        // "}" -> the body must materialize as many bounded recyclable rows, not
        // as one giant TextView (bounded UI work). Exact row count depends on
        // the pretty-printer's line shape, so the contract is asserted
        // semantically: many bounded rows, no visible line > 500 chars, and
        // the full text recoverable via raw copy.
        waitFor("500k line chunked into bounded items") {
            payloadAdapterCount(detail, R.id.chuckest_response_payload) > 100
        }
        val visibleLineLengths = mainState {
            val list = detail.findViewById<ListView>(R.id.chuckest_response_payload)
            (0 until minOf(6, list.childCount)).map { i ->
                (list.getChildAt(i) as? TextView)?.text?.length ?: 0
            }
        }
        visibleLineLengths.forEachIndexed { i, len ->
            assertTrue(
                "no display line exceeds the 500-char threshold (child $i)",
                len <= 500,
            )
        }

        // Every character remains available: raw copy == the exact 250k line.
        clickCopy(detail, R.id.chuckest_copy_response_raw)
        waitFor("big raw copy on clipboard") { clipText() != null && clipText()!!.length == 250_000 }
        assertEquals(body, clipText()!!)
        saveScreenshot(detail, "big-json")
    }

    // ------------------------------------------------------------------
    // F035 / F047: missing and deleted IDs
    // ------------------------------------------------------------------

    @Test
    fun missingAndDeletedIdsShowWorkingStates() {
        // Missing id: working state set synchronously in onCreate.
        val missing = launchDetail(null)
        assertEquals(
            context.getString(R.string.chuckest_detail_missing_id),
            titleText(missing),
        )
        main { missing.finish() }

        // Deleted id: the worker load finds no row -> not-found state.
        capture("GET", "/del/one")
        awaitRowCount(1, "path = ?", "/del/one")
        val id = rowIdFor("/del/one")
        deleteRowById(id)
        val deleted = launchDetail(id)
        waitFor("deleted detail settled") {
            titleText(deleted) != context.getString(R.string.chuckest_loading)
        }
        assertEquals(context.getString(R.string.chuckest_detail_not_found), titleText(deleted))
        saveScreenshot(deleted, "not-found")
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    /**
     * One real HTTP round trip captured by the interceptor (public path only).
     * [requestMediaType] defaults to application/json; [redaction] adds
     * runtime header redaction; [maxContentLength] overrides the capture budget.
     */
    private fun capture(
        method: String,
        path: String,
        requestBody: String? = null,
        requestMediaType: String = "application/json",
        headers: Map<String, String> = emptyMap(),
        response: MockResponse = MockResponse().setResponseCode(200).setBody("hello"),
        maxContentLength: Long = ChuckestInterceptor.DEFAULT_MAX_CONTENT_LENGTH,
        redaction: List<String> = emptyList(),
    ) {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(response)
            val builder = ChuckestInterceptor.Builder(context).collector(collector)
                .maxContentLength(maxContentLength)
            redaction.forEach { builder.redactHeaders(it) }
            val interceptor = builder.build()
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

    /** Inserts a completed GET row with a decoded PNG in responseImage (F035 image). */
    private fun insertImageRow(id: Long, png: ByteArray) {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            val stmt = db.compileStatement(
                "INSERT INTO transactions (id, requestDate, responseDate, tookMs, protocol, " +
                    "method, url, host, path, scheme, responseCode, responseMessage, " +
                    "responsePayloadSize, responseContentType, responseImage) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            )
            stmt.bindLong(1, id)
            stmt.bindLong(2, System.currentTimeMillis() - 1_000L)
            stmt.bindLong(3, System.currentTimeMillis())
            stmt.bindLong(4, 50L)
            stmt.bindString(5, "http/1.1")
            stmt.bindString(6, "GET")
            stmt.bindString(7, "http://img.invalid/img/pic")
            stmt.bindString(8, "img.invalid")
            stmt.bindString(9, "/img/pic")
            stmt.bindString(10, "http")
            stmt.bindLong(11, 200L)
            stmt.bindString(12, "OK")
            stmt.bindLong(13, png.size.toLong())
            stmt.bindString(14, "image/png")
            stmt.bindBlob(15, png)
            stmt.executeInsert()
        } finally {
            db.close()
        }
    }

    /** Generates a small real PNG so BitmapFactory has something to decode. */
    private fun makePng(): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(0xFFCC3333.toInt())
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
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

    private fun launchDetail(id: Long?): Activity {
        val old = detailActivity
        main {
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context, DETAIL_ACTIVITY)
            if (id != null) intent.putExtra(EXTRA_TRANSACTION_ID, id)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        waitFor("detail activity to start") { detailActivity != null && detailActivity !== old }
        return detailActivity!!
    }

    private fun waitForNewDetailActivity(old: Activity): Activity {
        waitFor("new detail activity after recreation") { detailActivity != null && detailActivity !== old }
        return detailActivity!!
    }

    private fun clickTab(activity: Activity, viewId: Int) {
        main { activity.findViewById<Button>(viewId).performClick() }
    }

    private fun clickCopy(activity: Activity, viewId: Int) {
        main { activity.findViewById<Button>(viewId).performClick() }
    }

    private fun titleText(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_detail_title).text.toString() }

    private fun urlToggleVisible(activity: Activity): Boolean =
        mainState { activity.findViewById<View>(R.id.chuckest_url_toggle).visibility == View.VISIBLE }

    private fun overviewValue(activity: Activity, viewId: Int): String =
        mainState {
            activity.findViewById<TextView>(viewId)?.text?.toString().orEmpty()
        }

    private fun requestStatusText(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_request_status).text.toString() }

    private fun copyButtonEnabled(activity: Activity, viewId: Int): Boolean =
        mainState { activity.findViewById<Button>(viewId).isEnabled }

    /** Visible row text of a payload ListView (lines settle on layout passes). */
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

    private fun payloadAdapterCount(activity: Activity, viewId: Int): Int =
        mainState { activity.findViewById<ListView>(viewId).adapter.count }

    /** Text of a specific payload row index (0 = first visible row). */
    private fun firstPayloadLineText(activity: Activity, viewId: Int, row: Int): String =
        mainState {
            val list = activity.findViewById<ListView>(viewId)
            val child = list.getChildAt(row) ?: return@mainState ""
            if (child is TextView) child.text.toString() else ""
        }

    private fun firstPayloadItemIsImage(activity: Activity, viewId: Int): Boolean =
        mainState {
            val list = activity.findViewById<ListView>(viewId)
            list.childCount > 0 && list.getChildAt(0) is ImageView
        }

    private fun clipText(): CharSequence? =
        mainState {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.primaryClip?.getItemAt(0)?.text
        }

    private fun assertTabVisible(activity: Activity, overview: Boolean, request: Boolean, response: Boolean) {
        // Read visibility on the main thread, assert on the test thread —
        // JUnit exceptions raised inside a posted main-thread block are lost.
        val vis = mainState {
            Triple(
                activity.findViewById<View>(R.id.chuckest_overview_container).visibility,
                activity.findViewById<View>(R.id.chuckest_request_container).visibility,
                activity.findViewById<View>(R.id.chuckest_response_container).visibility,
            )
        }
        assertEquals(
            "overview tab visibility",
            if (overview) View.VISIBLE else View.GONE,
            vis.first,
        )
        assertEquals(
            "request tab visibility",
            if (request) View.VISIBLE else View.GONE,
            vis.second,
        )
        assertEquals(
            "response tab visibility",
            if (response) View.VISIBLE else View.GONE,
            vis.third,
        )
    }

    private fun saveScreenshot(activity: Activity, name: String) {
        main {
            val decor = activity.window.decorView
            if (decor.width == 0 || decor.height == 0) return@main
            val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            decor.draw(Canvas(bitmap))
            File(context.filesDir, "p13-$name.png").let { file ->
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

    private fun rowIdFor(path: String): Long = rowIdByPathLike(path)

    private fun rowIdByPathLike(marker: String): Long {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            val id: Long? = db.rawQuery(
                "SELECT id FROM transactions WHERE path LIKE ? ORDER BY id LIMIT 1",
                arrayOf("%$marker%"),
            ).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            return requireNotNull(id) { "no row with path LIKE %$marker%" }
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
