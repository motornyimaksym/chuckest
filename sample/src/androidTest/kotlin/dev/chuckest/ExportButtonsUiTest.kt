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
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * smoke: the export action buttons are present and enabled once a
 * transaction is loaded (details: share log/curl/txt/har + save body; list:
 * export/save txt/har). Deep chooser/document-picker interactions are covered
 * by the library-level ExportIntegrationTest (resolver/provider).
 */
@RunWith(AndroidJUnit4::class)
class ExportButtonsUiTest {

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

    @Test
    fun detailExportButtonsAreEnabledWhenTransactionLoaded() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            client.newCall(Request.Builder().url(server.url("/export/one")).build()).execute().use { it.body!!.string() }
        } finally {
            server.shutdown()
        }
        awaitRowCount(1)

        val detail = launchDetail(rowIdFor())
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }

        assertTrue("share log enabled", buttonEnabled(detail, R.id.chuckest_share_log))
        assertTrue("share curl enabled", buttonEnabled(detail, R.id.chuckest_share_curl))
        assertTrue("share txt enabled", buttonEnabled(detail, R.id.chuckest_share_txt))
        assertTrue("share har enabled", buttonEnabled(detail, R.id.chuckest_share_har))
        // GET has no request body -> save-body disabled for request, enabled for response.
        assertTrue("save request body disabled without body", !buttonEnabled(detail, R.id.chuckest_save_request_body))
        assertTrue("save response body enabled", buttonEnabled(detail, R.id.chuckest_save_response_body))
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

    private fun titleText(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_detail_title).text.toString() }

    private fun buttonEnabled(activity: Activity, id: Int): Boolean =
        mainState { activity.findViewById<Button>(id).isEnabled }

    private fun awaitRowCount(expected: Int) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (rowCount() >= expected) return
            Thread.sleep(POLL_MS)
        }
        fail("rows not created")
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
        private const val DETAIL_ACTIVITY = "dev.chuckest.internal.ui.TransactionDetailsActivity"
        private const val POLL_MS = 50L
        private const val TIMEOUT_MS = 20_000L
    }
}
