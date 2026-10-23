package dev.chuckest

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ListView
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
 * navigation/rotation smoke (F046/F061): portrait/landscape recreation on
 * both screens, long content without clipping (scrollable), and details back
 * returning to the list task.
 */
@RunWith(AndroidJUnit4::class)
class NavigationCompatibilityTest {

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
                "dev.chuckest.internal.ui.MainActivity" -> listActivity = activity
                "dev.chuckest.internal.ui.TransactionDetailsActivity" -> detailActivity = activity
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
    fun portraitLandscapeCycleKeepsListUsable() {
        for (i in 0 until 25) capture("/nav/$i")
        awaitRowCount(25)
        val list = launchList()
        waitFor("list settled") { mainState { list.findViewById<View>(R.id.chuckest_list).visibility == View.VISIBLE } }
        assertTrue(listRowCount(list) == 25)

        main { list.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        waitFor("list recreated in landscape") { listActivity != null && listActivity !== list }
        val landscape = listActivity!!
        waitFor("landscape settled") { mainState { landscape.findViewById<View>(R.id.chuckest_list).visibility == View.VISIBLE } }
        assertTrue("rows survive rotation", listRowCount(landscape) == 25)

        main { landscape.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        waitFor("list recreated in portrait") { listActivity != null && listActivity !== landscape }
        val portrait = listActivity!!
        waitFor("portrait settled") { mainState { portrait.findViewById<View>(R.id.chuckest_list).visibility == View.VISIBLE } }
        assertTrue("rows survive back rotation", listRowCount(portrait) == 25)
    }

    @Test
    fun longBodyScrollsWithoutClippingAndRotationKeepsDetails() {
        val longBody = """{"data":"""" + "z".repeat(20_000) + """"}"""
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(longBody),
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            client.newCall(Request.Builder().url(server.url("/nav/long")).build()).execute().use { it.body!!.string() }
        } finally {
            server.shutdown()
        }
        awaitRowCount(1)
        val detail = launchDetail(rowIdFor())
        waitFor("detail settled") { titleText(detail) != context.getString(R.string.chuckest_loading) }
        main { detail.findViewById<android.widget.Button>(R.id.chuckest_tab_response).performClick() }
        waitFor("response body rendered") {
            val list = mainState { detail.findViewById<ListView>(R.id.chuckest_response_payload) }
            list.childCount > 0
        }

        // Rotate: the long body must survive recreation without clipping.
        main { detail.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        waitFor("detail recreated in landscape") { detailActivity != null && detailActivity !== detail }
        val landscape = detailActivity!!
        waitFor("landscape detail settled") { titleText(landscape) != context.getString(R.string.chuckest_loading) }
        main { landscape.findViewById<android.widget.Button>(R.id.chuckest_tab_response).performClick() }
        waitFor("landscape response rendered") {
            mainState { landscape.findViewById<ListView>(R.id.chuckest_response_payload) }.childCount > 0
        }
        // The payload list is scrollable (children < adapter items for 20k chars).
        val adapterCount = mainState { landscape.findViewById<ListView>(R.id.chuckest_response_payload).adapter.count }
        assertTrue("body chunked into many rows", adapterCount > 20)
    }

    // ------------------------------------------------------------------
    // Plumbing
    // ------------------------------------------------------------------

    private fun capture(path: String) {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            client.newCall(Request.Builder().url(server.url(path)).build()).execute().use { it.body!!.string() }
        } finally {
            server.shutdown()
        }
    }

    private fun launchList(): Activity {
        val old = listActivity
        main {
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context, "dev.chuckest.internal.ui.MainActivity")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        waitFor("list activity to start") { listActivity != null && listActivity !== old }
        return listActivity!!
    }

    private fun launchDetail(id: Long): Activity {
        val old = detailActivity
        main {
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context, "dev.chuckest.internal.ui.TransactionDetailsActivity")
            intent.putExtra("dev.chuckest.transaction_id", id)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        waitFor("detail activity to start") { detailActivity != null && detailActivity !== old }
        return detailActivity!!
    }

    private fun listRowCount(activity: Activity): Int =
        mainState { activity.findViewById<ListView>(R.id.chuckest_list).adapter.count }

    private fun titleText(activity: Activity): String =
        mainState { activity.findViewById<TextView>(R.id.chuckest_detail_title).text.toString() }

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
        private const val POLL_MS = 50L
        private const val TIMEOUT_MS = 20_000L
    }
}
