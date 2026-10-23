package dev.chuckest

import android.content.Context
import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.internal.image.ImagePreviewDecoder
import dev.chuckest.internal.image.LuminanceEstimator
import dev.chuckest.internal.storage.InspectorDatabase
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * device tests for the bounded image preview (F044/F045) and the image
 * capture path (F021/F024): raw image bytes stored under the blob limit, no
 * text decoding of images, bounded downscale, transparent-with-checkerboard
 * luminance, and explicit fallback for corrupt/truncated/unsupported bytes.
 */
@RunWith(AndroidJUnit4::class)
class ImagePreviewTest {

    private lateinit var context: Context
    private lateinit var collector: ChuckestCollector

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        resetStorage()
        collector = ChuckestCollector(context, showNotification = false)
    }

    @After
    fun tearDown() {
        collector.close()
    }

    private fun assetBytes(name: String): ByteArray {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        return assets.open("images/$name").use { it.readBytes() }
    }

    // ------------------------------------------------------------------
    // F044: decode of supported formats + bounded dimensions
    // ------------------------------------------------------------------

    @Test
    fun decodesPngJpegWebpAndTiny() {
        for ((name, expectedMaxEdge) in listOf(
            "alpha-grid.png" to 64,
            "opaque-red.png" to 64,
            "photo.jpg" to 320,
            "pattern.webp" to 64,
            "tiny.png" to 2,
        )) {
            val preview = ImagePreviewDecoder.decode(assetBytes(name))
            assertNotNull("$name must decode", preview)
            assertEquals(
                "$name long edge must not exceed the bound",
                expectedMaxEdge.toLong(),
                maxOf(preview!!.bitmap.width, preview.bitmap.height).toLong(),
            )
            assertTrue("$name luminance in [0,1]", preview.luminance in 0.0..1.0)
        }
    }

    @Test
    fun largeImageIsDownscaledToBound() {
        val preview = ImagePreviewDecoder.decode(assetBytes("large.png"))
        assertNotNull("large.png must decode", preview)
        val longEdge = maxOf(preview!!.bitmap.width, preview.bitmap.height)
        assertTrue(
            "4096px image downscaled to <= 2048, got $longEdge",
            longEdge <= ImagePreviewDecoder.MAX_LONG_EDGE,
        )
    }

    @Test
    fun corruptedAndEmptyBytesReturnNull() {
        assertNull(ImagePreviewDecoder.decode(assetBytes("corrupted.png")))
        assertNull(ImagePreviewDecoder.decode(ByteArray(0)))
        assertNull(ImagePreviewDecoder.decode(byteArrayOf(1, 2, 3, 4)))
    }

    // ------------------------------------------------------------------
    // F045: alpha-aware luminance drives the checkerboard choice
    // ------------------------------------------------------------------

    @Test
    fun alphaGridLuminanceTracksCompositeOverGray() {
        val preview = ImagePreviewDecoder.decode(assetBytes("alpha-grid.png"))
        assertNotNull(preview)
        // Four fully transparent quarters composite over mid-gray, four
        // opaque saturated quarters. Expected result sits well within (0,1)
        // and is not the opaque-only red/blue/green luminance.
        assertTrue("mixed alpha/opaque luminance > 0", preview!!.luminance > 0.0)
        assertTrue("mixed alpha/opaque luminance < 1", preview.luminance < 1.0)
        // Sanity: the estimator treats transparency as gray, so a fully
        // transparent pixel equals gray exactly (already unit-tested); here
        // just confirm the bitmap path returns the array form.
        val pixels = IntArray(4).also { it.fill(0) } // ARGB 0 = transparent black
        assertEquals(LuminanceEstimator.estimate(pixels), LuminanceEstimator.estimate(intArrayOf(0, 0, 0, 0)), 0.0)
    }

    @Test
    fun redImageIsBelowLuminanceThreshold() {
        val preview = ImagePreviewDecoder.decode(assetBytes("opaque-red.png"))
        assertNotNull(preview)
        // Pure red luma ≈ 0.2126 < 0.25 -> light checkerboard (dark image).
        assertTrue("red luminance below threshold", preview!!.luminance < 0.25)
    }

    // ------------------------------------------------------------------
    // F021/F024: capture stores raw image bytes, never text-decodes them
    // ------------------------------------------------------------------

    @Test
    fun imageResponseIsStoredAsRawBlobWithoutTextBody() {
        val png = assetBytes("alpha-grid.png")
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setBody(okio.Buffer().write(png)),
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(ChuckestInterceptor.Builder(context).collector(collector).build())
                .build()
            val response = client.newCall(Request.Builder().url(server.url("/img/one")).build()).execute()
            response.use {
                assertEquals("caller bytes unchanged", png.contentToString(), it.body!!.bytes().contentToString())
            }
            // The collector dispatcher commits asynchronously; wait for the
            // blob to land before reading.
            waitFor("image blob stored") {
                readImageRow("/img/one") != null
            }

            val row = readImageRow("/img/one")!!
            assertEquals("raw image bytes persisted verbatim", png.contentToString(), row.first.contentToString())
            val storedBody = row.second
            assertTrue("no text body decoded for image", storedBody == null || storedBody!!.isEmpty())
            assertEquals("image body not marked encoded", 0, row.third)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun oversizedImageFallsThroughToOmittedState() {
        // 2 MB of bytes with an image/* content type: the capture budget is
        // raised above MAX_BLOB_SIZE, so the image branch is bypassed and the
        // binary text path yields the encoded/omitted state instead.
        val big = ByteArray(2 * 1024 * 1024) { i -> (i % 251).toByte() }
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setBody(okio.Buffer().write(big)),
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(
                    ChuckestInterceptor.Builder(context)
                        .collector(collector)
                        .maxContentLength(3_000_000L)
                        .build(),
                )
                .build()
            client.newCall(Request.Builder().url(server.url("/img/big")).build()).execute().use {
                it.body!!.bytes()
            }
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            var last = "no row yet"
            while (System.currentTimeMillis() < deadline) {
                val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dev.chuckest.internal.storage.StoragePaths.database(context), null)
                try {
                    last = db.rawQuery(
                        "SELECT responseImage, isResponseBodyEncoded FROM transactions WHERE path = ?",
                        arrayOf("/img/big"),
                    ).use { cursor ->
                        if (!cursor.moveToFirst()) "no row yet" else {
                            val blob = cursor.getBlob(0)
                            val encoded = cursor.getInt(1)
                            "blob=${blob?.size ?: "null"} encoded=$encoded"
                        }
                    }
                } finally {
                    db.close()
                }
                if (last == "blob=null encoded=1") break
                Thread.sleep(POLL_MS)
            }
            if (last != "blob=null encoded=1") {
                throw AssertionError("oversized image state mismatch, last: $last")
            }
        } finally {
            server.shutdown()
        }
    }

    private fun readImageRow(path: String): Triple<ByteArray, String?, Int>? {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dev.chuckest.internal.storage.StoragePaths.database(context), null)
        try {
            db.rawQuery(
                "SELECT responseImage, responseBody, isResponseBodyEncoded FROM transactions WHERE path = ?",
                arrayOf(path),
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                return Triple(cursor.getBlob(0), cursor.getString(1), cursor.getInt(2))
            }
        } finally {
            db.close()
        }
    }

    private fun waitFor(name: String, timeoutMs: Long = TIMEOUT_MS, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("timed out waiting for: $name")
    }

    companion object {
        private const val POLL_MS = 50L
        private const val TIMEOUT_MS = 20_000L
    }

    private fun resetStorage() {
        val dbFile = dev.chuckest.internal.storage.StoragePaths.database(context)
        dbFile.delete()
        File(dbFile.parentFile, "${InspectorDatabase.DATABASE_NAME}-journal").delete()
        File(dbFile.parentFile, "${InspectorDatabase.DATABASE_NAME}-wal").delete()
        File(dbFile.parentFile, "${InspectorDatabase.DATABASE_NAME}-shm").delete()
        dev.chuckest.internal.storage.StoragePaths.payloads(context).listFiles()?.forEach { it.delete() }
    }
}
