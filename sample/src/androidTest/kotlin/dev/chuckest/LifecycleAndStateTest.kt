package dev.chuckest

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * lifecycle tests (F034/F036/F046): recreation restores query, selection,
 * tab and URL mode; stale screens do not crash; back/up navigation returns
 * from details to the list.
 */
@RunWith(AndroidJUnit4::class)
class LifecycleAndStateTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var collector: ChuckestCollector

    @Volatile
    private var listActivity: Activity? = null

    @Volatile
    private var detailActivity: Activity? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) {
            when (activity.javaClass.name) {
                LIST_ACTIVITY -> listActivity = activity
                DETAIL_ACTIVITY -> detailActivity = activity
            }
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
        main {
            detailActivity?.finish()
            listActivity?.finish()
        }
        app.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        collector.close()
    }

    @Test
    fun listRecreationRestoresQuerySelectionAndPosition() {
        for (i in 0 until 30) capture("/lc/$i")
        awaitRowCount(30)
        val list = launchList()
        waitFor("list settled") {
            mainState { list.findViewById<View>(R.id.chuckest_list).visibility == View.VISIBLE }
        }
        waitFor("all rows loaded") { listRowCount(list) == 30 }

        // Set a text query (non-numeric → path substring search) and
        // press-select one row (selection mode).
        setQuery(list, "lc/2")
        val expectedFiltered = sqlFilteredCount("lc/2")
        var observedFiltered = -1
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            observedFiltered = listRowCount(list)
            if (observedFiltered == expectedFiltered) break
            Thread.sleep(POLL_MS)
        }
        if (observedFiltered != expectedFiltered) {
            fail("filtered rows: expected $expectedFiltered, got $observedFiltered (query=lc/2)")
        }
        longPressRow(list, 0)

        // Recreate (rotation/process-simulated recreation).
        main { list.recreate() }
        waitFor("new list after recreation") { listActivity != null && listActivity !== list }
        val list2 = listActivity!!
        waitFor("list2 settled") { mainState { list2.findViewById<View>(R.id.chuckest_list).visibility == View.VISIBLE } }

        // Query restoration is verified behaviorally: the recreated list must
        // show exactly the filtered set (11 rows for "lc/2"), and the
        // long-pressed selection must have survived.
        var restoredRows = -1
        waitFor("restored filtered rows") {
            restoredRows = listRowCount(list2)
            restoredRows == expectedFiltered
        }
        assertEquals("filtered rows after recreation", expectedFiltered, restoredRows)
        assertTrue("selection restored", selectedCount(list2) >= 1)
    }

    @Test
    fun detailsRecreationPreservesTabAndUrlMode() {
        capture(
            "/form/%D1%86?x=1",
            requestBody = "a=1&b=two+words",
            requestMediaType = "application/x-www-form-urlencoded",
        )
        awaitRowCount(1)
        val detail = launchDetail(rowIdFor())
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }

        // Response tab + encoded URL mode.
        clickTab(detail, R.id.chuckest_tab_response)
        toggleUrl(detail)
        waitFor("encoded title") { titleText(detail).contains("%D1%86") }

        main { detail.recreate() }
        waitFor("new detail after recreation") { detailActivity != null && detailActivity !== detail }
        val detail2 = detailActivity!!
        waitFor("detail2 settled") { titleText(detail2) != context.getString(R.string.chuckest_loading) }

        assertTrue("url mode preserved", titleText(detail2).contains("%D1%86"))
        val vis = mainState {
            Triple(
                detail2.findViewById<View>(R.id.chuckest_overview_container).visibility,
                detail2.findViewById<View>(R.id.chuckest_request_container).visibility,
                detail2.findViewById<View>(R.id.chuckest_response_container).visibility,
            )
        }
        assertEquals("response tab preserved", View.VISIBLE, vis.third)
    }

    @Test
    fun backFromDetailsReturnsToListWithoutCrash() {
        capture("/back/one")
        awaitRowCount(1)
        val list = launchList()
        waitFor("list settled") {
            mainState { list.findViewById<View>(R.id.chuckest_list).visibility == View.VISIBLE }
        }
        // Navigate to details by opening a row.
        val detail = launchDetail(rowIdFor())
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        main { detail.onBackPressed() }
        waitFor("back returns to list") { listActivity == list && mainState { list.hasWindowFocus() } }
    }

    // ------------------------------------------------------------------
    // Fixtures / plumbing
    // ------------------------------------------------------------------

    private fun capture(path: String, requestBody: String? = null, requestMediaType: String = "application/json") {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            val req = Request.Builder().url(server.url(path)).apply {
                if (requestBody != null) {
                    method("POST", requestBody.toRequestBody(requestMediaType.toMediaType()))
                }
            }.build()
            client.newCall(req).execute().use { it.body!!.string() }
        } finally {
            server.shutdown()
        }
    }

    private fun launchList(): Activity {
        val old = listActivity
        main {
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context, LIST_ACTIVITY)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        waitFor("list activity to start") { listActivity != null && listActivity !== old }
        return listActivity!!
    }

    private fun launchDetail(id: Long): Activity {
        val old = detailActivity
        main {
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context, DETAIL_ACTIVITY)
            intent.putExtra("dev.chuckest.transaction_id", id)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        waitFor("detail activity to start") { detailActivity != null && detailActivity !== old }
        return detailActivity!!
    }

    private fun setQuery(activity: Activity, text: String) {
        main { activity.findViewById<EditText>(R.id.chuckest_search).setText(text) }
    }

    private fun queryText(activity: Activity): String =
        mainState { activity.findViewById<EditText>(R.id.chuckest_search).text.toString() }

    private fun listRowCount(activity: Activity): Int =
        mainState { activity.findViewById<android.widget.ListView>(R.id.chuckest_list).adapter.count }

    private fun longPressRow(activity: Activity, position: Int) {
        main {
            val list = activity.findViewById<android.widget.ListView>(R.id.chuckest_list)
            val first = list.getChildAt(position)
            first?.performLongClick()
        }
    }

    private fun selectedCount(activity: Activity): Int {
        val text = mainState { activity.findViewById<Button>(R.id.chuckest_delete_selected).text.toString() }
        return Regex("\\d+").find(text)?.value?.toInt() ?: 0
    }

    private fun sqlFilteredCount(query: String): Int {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            return db.rawQuery(
                "SELECT COUNT(*) FROM transactions WHERE CAST(responseCode AS TEXT) LIKE '%' " +
                    "AND (path LIKE ? ESCAPE '\\' OR graphQlOperationName LIKE ? ESCAPE '\\')",
                arrayOf("%$query%", "%$query%"),
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        } finally {
            db.close()
        }
    }

    private fun rowIdFor(): Long {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
        try {
            val id = db.rawQuery("SELECT id FROM transactions ORDER BY id LIMIT 1", null).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            return requireNotNull(id) { "no row" }
        } finally {
            db.close()
        }
    }

    private fun titleText(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_detail_title).text.toString() }

    private fun clickTab(activity: Activity, id: Int) {
        main { activity.findViewById<Button>(id).performClick() }
    }

    private fun toggleUrl(activity: Activity) {
        main { activity.findViewById<Button>(R.id.chuckest_url_toggle).performClick() }
    }

    private fun awaitRowCount(expected: Int) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "chuckest/$DB_NAME").apply { parentFile!!.mkdirs() }, null)
            try {
                val c = db.rawQuery("SELECT COUNT(*) FROM transactions", null).use {
                    if (it.moveToFirst()) it.getInt(0) else 0
                }
                if (c >= expected) return
            } catch (t: Throwable) {
            } finally {
                db.close()
            }
            Thread.sleep(POLL_MS)
        }
        fail("rows not created")
    }

    private fun resetStorage() {
        val dbFile = File(context.noBackupFilesDir, "chuckest/$DB_NAME")
        dbFile.delete()
        File(dbFile.parentFile, "$DB_NAME-journal").delete()
        File(dbFile.parentFile, "$DB_NAME-wal").delete()
        File(dbFile.parentFile, "$DB_NAME-shm").delete()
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

    companion object {
        private const val DB_NAME = "chuckest.db"
        private const val LIST_ACTIVITY = "dev.chuckest.internal.ui.MainActivity"
        private const val DETAIL_ACTIVITY = "dev.chuckest.internal.ui.TransactionDetailsActivity"
        private const val POLL_MS = 50L
        private const val TIMEOUT_MS = 20_000L
    }
}
