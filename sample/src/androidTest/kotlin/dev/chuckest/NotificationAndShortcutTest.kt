package dev.chuckest

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.Chuckest
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * device tests (F058–F060): notification buffer/count/clear/dismiss,
 * foreground suppression, showNotification=false, permission-agnostic capture,
 * and dynamic shortcut registration (once per process).
 */
@RunWith(AndroidJUnit4::class)
class NotificationAndShortcutTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var collector: ChuckestCollector

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        app = context.applicationContext as Application
        resetStorage()
        grantNotificationPermission()
        app.registerActivityLifecycleCallbacks(lifecycleCallbacks)
        // A previous test can leave the inspector on screen; while the library
        // considers itself foreground it deliberately skips every notification,
        // which would silently swallow this test's posts. Proving posts work with
        // a throwaway collector (and then wiping that probe capture) makes the
        // precondition observable instead of assumed.
        awaitPostableNotifications()
        resetStorage()
        notificationManager().cancelAll()
        collector = ChuckestCollector(context, showNotification = true)
    }

    @After
    fun tearDown() {
        if (::collector.isInitialized) collector.close()
        // The foreground-suppression test puts the inspector on screen, and the
        // library then skips every later notification in this process. finish
        // is asynchronous, so waiting for the stop callback before unregistering
        // keeps the next test from inheriting the suppression.
        main { inspectorActivity?.finish() }
        awaitInspectorStopped()
        inspectorActivity = null
        app.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        notificationManager().cancelAll()
    }

    /**
     * Blocks until the inspector stop callback has actually been delivered. The
     * extra main-thread round-trip matters: the library clears its own foreground
     * flag in onStop, dispatched in the same main-thread pass as the callback
     * observed here, so returning only after the looper drains covers both.
     */
    private fun awaitInspectorStopped(timeoutMs: Long = BACKGROUND_TIMEOUT_MS) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (inspectorResumed && System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
        }
        main { }
    }

    /**
     * Proves the current process is allowed to post notifications, using a
     * throwaway collector and a probe capture. On platforms that expose active
     * notification enumeration (API 23+) the probe requires the notification to
     * actually appear; below that the platform offers no observation API, so the
     * probe verifies the capture path and the enabled flag instead. If the
     * platform shows nothing, the inspector is still considered foreground by the
     * library, so the activities are finished and the probe retried; a process
     * that cannot post at all fails rather than letting a suppression assertion
     * pass vacuously.
     */
    private fun awaitPostableNotifications(probes: Int = 3) {
        var last = "no probe attempted"
        repeat(probes) { attempt ->
            val probe = ChuckestCollector(context, showNotification = true)
            try {
                notificationManager().cancelAll()
                capture("/probe/$attempt", collectorOverride = probe)
                val deadline = System.currentTimeMillis() + PROBE_TIMEOUT_MS
                var posted = false
                var captured = false
                while (System.currentTimeMillis() < deadline) {
                    if (POST_OBSERVABLE) {
                        posted = activeNotification() != null
                        if (posted) break
                    } else {
                        captured = rowCount() >= 1
                        if (captured) break
                    }
                    Thread.sleep(POLL_MS)
                }
                if (posted || (!POST_OBSERVABLE && captured)) return
                last = "probe ${attempt + 1}: no notification after a background capture"
            } finally {
                probe.close()
            }
            // Likely still foreground from a previous test: tear activities down
            // and let the library observe the stop before probing again.
            main { inspectorActivity?.finish() }
            awaitInspectorStopped()
        }
        fail(
            "notifications are not postable in this process; $last. " +
                "channel=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) notificationManager()
                    .getNotificationChannel(CHANNEL_ID)?.importance else "n/a"} " +
                "enabled=${notificationManager().areNotificationsEnabled()} " +
                "active=${if (POST_OBSERVABLE) notificationManager().activeNotifications.size else "n/a"}",
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var inspectorActivity: Activity? = null

    @Volatile
    private var inspectorResumed: Boolean = false

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

        override fun onActivityStarted(activity: Activity) {}

        override fun onActivityResumed(activity: Activity) {
            // Only onResume means "inspector is on screen"; onCreate would let the
            // suppression assertion race ahead of the library's own foreground flag.
            if (activity.javaClass.name == INSPECTOR_ACTIVITY) {
                inspectorActivity = activity
                inspectorResumed = true
            }
        }

        override fun onActivityPaused(activity: Activity) {}

        override fun onActivityStopped(activity: Activity) {
            if (activity.javaClass.name == INSPECTOR_ACTIVITY) inspectorResumed = false
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

        override fun onActivityDestroyed(activity: Activity) {}
    }

    private fun main(block: () -> Unit) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(10, TimeUnit.SECONDS)) { "main-thread task timed out" }
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /**
     * POST_NOTIFICATIONS is a runtime permission on API 33+ (targetSdk 35) and the
     * platform silently drops notifications without it. The library declares the
     * permission, exactly like upstream, so the host must hold it: the suite grants
     * it the way a user grant would, which is the state every posting contract
     * below is written against. The permission is never revoked here — revoking it
     * from inside the process makes the platform kill the app ("permissions
     * revoked") and blocking the channel is irreversible (the platform refuses to
     * raise importance back), so neither is a usable test lever. Below API 33 the
     * permission does not exist and the grant is skipped.
     */
    private fun grantNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val output = runShellCommand(
            "pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS",
        )
        assertTrue("pm grant POST_NOTIFICATIONS failed: $output", output.isBlank())
        assertTrue(
            "the host must be allowed to post notifications",
            notificationManager().areNotificationsEnabled(),
        )
    }

    private fun runShellCommand(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command).use { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
            }

    private fun capture(path: String, collectorOverride: ChuckestCollector? = null) {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val client = OkHttpClient.Builder()
                .addInterceptor(
                    ChuckestInterceptor.Builder(context)
                        .collector(collectorOverride ?: collector)
                        .build(),
                )
                .build()
            client.newCall(Request.Builder().url(server.url(path)).build()).execute().use { it.body!!.string() }
        } finally {
            server.shutdown()
        }
    }

    /**
     * The active notification matching the inspector title, or null. The
     * platform only exposes active notification enumeration from API 23
     * (NotificationManager.activeNotifications); below that this helper returns
     * null, and callers that depend on observing posted state must guard on
     * [POST_OBSERVABLE] (the post/unpost contracts themselves are verified on
     * API 23+ devices, and the API 21/22 matrix verifies the capture paths
     * below them).
     */
    private fun activeNotification(): android.app.Notification? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        for (n in notificationManager().activeNotifications) {
            if (n.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "HTTP transactions") {
                return n.notification
            }
        }
        return null
    }

    private fun waitFor(name: String, timeoutMs: Long = TIMEOUT_MS, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(POLL_MS)
        }
        fail("timed out waiting for: $name")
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

    // ------------------------------------------------------------------
    // F058: buffer, count, latest 10
    // ------------------------------------------------------------------

    @Test
    fun notificationShowsLatestTenDistinctTransactionsWithCount() {
        // The platform rate-limits notify per package and silently drops the
        // excess, so a tight burst of captures leaves the posted notification
        // frozen at the last accepted post. Posting at a measured pace keeps every
        // refresh inside the platform's allowance; the contract under test (buffer
        // cap and distinct count) is asserted against the state the platform
        // actually accepted below.
        for (i in 0 until CAPTURES) {
            capture("/n/$i")
            Thread.sleep(POST_PACING_MS)
        }
        waitFor("$CAPTURES rows") { rowCount() == CAPTURES }
        if (!POST_OBSERVABLE) {
            // API < 23 exposes no active-notification enumeration, so the posted
            // content cannot be observed here; the capture/buffer contract is
            // still exercised (all CAPTURES commits above) and the visible-post
            // content contract runs on the API 23+ device legs.
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // The notification is refreshed by the same async dispatcher that
            // commits storage, so wait until it reflects all captures before
            // asserting its content. The last observed platform state goes into
            // the failure message, so a never-refreshed notification is reported
            // with the actual extras instead of a bare timeout.
            var seen = "no notification yet"
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val posted = activeNotification()
                seen = if (posted == null) {
                    "no notification yet"
                } else {
                    "subText=" + posted.extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT) +
                        " lines=" + posted.extras
                            .getCharSequenceArray(android.app.Notification.EXTRA_TEXT_LINES)?.joinToString("|")
                }
                if (seen.startsWith("subText=$CAPTURES ")) break
                Thread.sleep(POLL_MS)
            }
            val posted = notificationManager().activeNotifications
            val detail = "last state: $seen; active=${posted.size} " +
                posted.joinToString("; ") { sbn ->
                    "id=${sbn.id} subText=" + sbn.notification.extras
                        .getCharSequence(android.app.Notification.EXTRA_SUB_TEXT) +
                        " lines=" + sbn.notification.extras
                            .getCharSequenceArray(android.app.Notification.EXTRA_TEXT_LINES)?.size
                }
            val notification = activeNotification()
            assertNotNull("no notification posted; $detail", notification)
            val lines = notification!!.extras.getCharSequenceArray(android.app.Notification.EXTRA_TEXT_LINES)
            assertNotNull("inbox lines present; $detail", lines)
            assertTrue("inbox has at least one line", lines!!.isNotEmpty())
            // Newest first, and the buffer is capped at 10. The platform echoes
            // back only the leading lines it actually displays (fewer on newer
            // APIs), so the contract is asserted through the captured indices:
            // a strictly descending contiguous run starting at the newest
            // capture, and never containing captures older than the 10 newest.
            val indices = lines.map { line ->
                val match = Regex("/n/(\\d+)").find(line)
                assertNotNull("line without a captured path: $line", match)
                match!!.groupValues[1].toInt()
            }
            assertTrue("newest first, indices=$indices ($detail)", indices.first() == CAPTURES - 1)
            assertTrue(
                "descending contiguous run, indices=$indices",
                indices.zipWithNext().all { (newest, older) -> newest == older + 1 },
            )
            assertTrue(
                "buffer capped at $BUFFER_SIZE, indices=$indices",
                indices.size <= BUFFER_SIZE && indices.none { it < CAPTURES - BUFFER_SIZE },
            )
            val sub = notification.extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString()
            assertEquals("distinct count", CAPTURES.toString(), sub)
        } else {
            waitFor("notification posted with count") { activeNotification() != null }
            // API < 24: setNumber shows the count in the notification.
            assertEquals(CAPTURES, activeNotification()!!.number)
        }
    }

    // ------------------------------------------------------------------
    // F059: suppression + showNotification=false + permission-agnostic
    // ------------------------------------------------------------------

    @Test
    fun notificationSuppressedWhileInspectorForeground() {
        // Launches the list screen (the inspector foreground state is on).
        val intent = Intent(Intent.ACTION_VIEW).setClassName(context, INSPECTOR_ACTIVITY)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        // Wait for the real foreground state instead of sleeping blindly: the
        // suppression is only proven once the library has seen the inspector
        // resume (its own foreground flag is set on resume).
        waitFor("inspector resumed") { inspectorResumed }
        capture("/fg/one")
        waitFor("row captured while foreground") { rowCount() == 1 }
        Thread.sleep(500)
        if (POST_OBSERVABLE) {
            assertEquals("no notification while inspector foreground", null, activeNotification())
        }

        // Leaving the inspector must restore posting: this proves the gate is the
        // foreground state itself, and leaves the process un-suppressed for the
        // tests that run after this one.
        main { inspectorActivity?.finish() }
        awaitInspectorStopped()
        capture("/fg/two")
        waitFor("second row captured") { rowCount() == 2 }
        if (POST_OBSERVABLE) {
            waitFor("notification posts again after leaving the inspector") { activeNotification() != null }
        }
    }

    @Test
    fun showNotificationFalseDoesNotPostNotificationsButCaptureWorks() {
        val quiet = ChuckestCollector(context, showNotification = false)
        try {
            capture("/quiet/one", collectorOverride = quiet)
            waitFor("capture still works with notifications off") { rowCount() == 1 }
            Thread.sleep(500)
            if (POST_OBSERVABLE) {
                assertEquals("no notification when showNotification=false", null, activeNotification())
            }
        } finally {
            quiet.close()
        }
    }

    // ------------------------------------------------------------------
    // F058/F059: clear action + dismiss
    // ------------------------------------------------------------------

    /**
     * F058/F059 host integration contract: the inspector can only post because
     * the library manifest declares POST_NOTIFICATIONS for the host (like
     * upstream), and on API 26+ it posts through a channel that the controller
     * itself creates at a postable importance. Both are checked against the
     * platform after a real capture, together with the committed row.
     */
    @Test
    fun hostDeclaresNotificationPermissionAndControllerChannelIsPostable() {
        val requested = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.toList() ?: emptyList()
        assertTrue(
            "host must request POST_NOTIFICATIONS through the library manifest",
            requested.contains("android.permission.POST_NOTIFICATIONS"),
        )

        capture("/host/one")
        waitFor("row committed") { rowCount() == 1 }
        if (POST_OBSERVABLE) {
            waitFor("notification posted") { activeNotification() != null }
            assertTrue(
                "the platform must report notifications as enabled for the host",
                notificationManager().areNotificationsEnabled(),
            )
        } else {
            // API < 23 exposes no active-notification enumeration and the
            // per-app enabled switch predates it; the posting and channel
            // contracts are verified on the API 23+ device legs.
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = notificationManager().getNotificationChannel(CHANNEL_ID)
            assertNotNull("controller must create the inspector channel", channel)
            assertTrue(
                "controller channel must be postable, was importance=${channel!!.importance}",
                channel.importance > NotificationManager.IMPORTANCE_NONE,
            )
        }
    }

    @Test
    fun clearActionClearsDataAndNotification() {
        capture("/clear/one")
        waitFor("row") { rowCount() == 1 }
        if (!POST_OBSERVABLE) {
            // API < 23 exposes no active-notification enumeration, so the posted
            // notification (and its actions) cannot be read here; the clear
            // contract runs on the API 23+ device legs.
            return
        }
        waitFor("notification") { activeNotification() != null }

        // Trigger the notification's own Clear action (its PendingIntent) —
        // the same path a user tapping "Clear" would use.
        val clearAction = activeNotification()!!.actions.first { it.title.toString() == "Clear" }
        clearAction.actionIntent.send()
        waitFor("clear removed rows") { rowCount() == 0 }
        waitFor("clear removed notification") { activeNotification() == null }
    }

    @Test
    fun dismissNotificationsCancelsNotification() {
        capture("/dismiss/one")
        waitFor("row") { rowCount() == 1 }
        if (POST_OBSERVABLE) {
            waitFor("notification") { activeNotification() != null }
            Chuckest.dismissNotifications(context)
            waitFor("dismiss cancels notification") { activeNotification() == null }
        }
        // Capture still works afterwards.
        capture("/dismiss/two")
        waitFor("capture works after dismiss") { rowCount() == 2 }
    }

    // ------------------------------------------------------------------
    // F060: dynamic shortcut
    // ------------------------------------------------------------------

    @Test
    fun shortcutRegisteredOnceAcrossRepeatedInterceptorBuilds() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Production registers dynamic shortcuts only on API 26+; below that
            // the inspector must not register anything (verified from the
            // platform side rather than by skipping the case).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                val manager = context.getSystemService(Context.SHORTCUT_SERVICE)
                        as android.content.pm.ShortcutManager
                assertTrue(
                    "no dynamic shortcut registered below API 26",
                    manager.dynamicShortcuts.none { it.id == SHORTCUT_ID },
                )
            } else {
                assertNull("no shortcut service below API 25", context.getSystemService("shortcut"))
            }
            return
        }
        val manager = context.getSystemService(Context.SHORTCUT_SERVICE)
                as android.content.pm.ShortcutManager
        // Two independent interceptor builds (two clients).
        capture("/sc/one")
        capture("/sc/two")
        val shortcuts = manager.dynamicShortcuts.filter { it.id == SHORTCUT_ID }
        assertEquals("shortcut registered exactly once", 1, shortcuts.size)
        assertEquals(
            "launch target",
            "dev.chuckest.internal.ui.MainActivity",
            shortcuts[0].intent!!.component!!.className,
        )
    }

    private fun resetStorage() {
        val dbFile = File(context.noBackupFilesDir, "chuckest/$DB_NAME")
        dbFile.delete()
        File(dbFile.parentFile, "$DB_NAME-journal").delete()
        File(dbFile.parentFile, "$DB_NAME-wal").delete()
        File(dbFile.parentFile, "$DB_NAME-shm").delete()
    }

    companion object {
        private const val DB_NAME = "chuckest.db"
        private const val SHORTCUT_ID = "chuckest_inspector"
        private const val INSPECTOR_ACTIVITY = "dev.chuckest.internal.ui.MainActivity"
        // Must match NotificationController.Buffer.BUFFER_SIZE (internal to the library).
        private const val BUFFER_SIZE = 10
        // More captures than the buffer holds, so the cap is observable.
        private const val CAPTURES = 12
        // The platform only exposes active-notification enumeration from API 23.
        private val POST_OBSERVABLE = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        private const val PROBE_TIMEOUT_MS = 5_000L
        private const val BACKGROUND_TIMEOUT_MS = 10_000L
        // Spacing between captures so the platform accepts every notify instead
        // of silently dropping the burst (see the buffer/count test).
        private const val POST_PACING_MS = 400L
        // Must match NotificationController.CHANNEL_ID (internal to the library).
        private const val CHANNEL_ID = "chuckest_transactions"
        private const val POLL_MS = 50L
        private const val TIMEOUT_MS = 20_000L
    }
}
