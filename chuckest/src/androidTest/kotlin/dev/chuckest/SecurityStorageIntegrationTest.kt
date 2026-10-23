package dev.chuckest

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import dev.chuckest.api.*
import dev.chuckest.internal.export.ExportFiles
import dev.chuckest.internal.image.ImagePreviewDecoder
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.storage.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class SecurityStorageIntegrationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private fun reset() {
        SQLiteDatabase.deleteDatabase(StoragePaths.database(context))
        StoragePaths.payloads(context).deleteRecursively()
    }

    @Test fun multipleCollectorsNeverShareIdsOrBodies() {
        reset()
        val first = ChuckestCollector(context, false)
        val second = ChuckestCollector(context, false)
        first.dispatcher; second.dispatcher
        try {
            val a = first.onRequestSent(Transaction(url = "https://a.invalid", requestDate = 1))
            val b = second.onRequestSent(Transaction(url = "https://b.invalid", requestDate = 2))
            first.onRequestBodyCaptured(a, "A", false, byteArrayOf(65))
            second.onRequestBodyCaptured(b, "B", false, byteArrayOf(66))
            assertTrue(first.dispatcher.awaitIdle()); assertTrue(second.dispatcher.awaitIdle())
            assertNotEquals(a, b)
            TransactionStore(context).use {
                assertEquals(2, it.getAll().size)
                assertEquals("A", it.getById(a)!!.requestBody)
                assertEquals("B", it.getById(b)!!.requestBody)
            }
        } finally { first.close(); second.close(); reset() }
    }

    @Test fun recoveryRunsOnlyBeforeWritersCanOwnAStorageSession() {
        reset()
        val store = TransactionStore(context)
        val payloads = StoragePaths.payloads(context).apply { mkdirs() }
        val inFlight = File(payloads, "tx_123.resp").apply { writeText("synthetic in-flight body") }
        val temporary = File(payloads, ".tmp-tx_123.resp").apply { writeText("synthetic staged body") }
        TransactionStore(context).close()
        assertTrue(inFlight.exists()); assertTrue(temporary.exists())
        store.close()
        TransactionStore(context).use {
            assertFalse(inFlight.exists()); assertFalse(temporary.exists())
        }
        reset()
    }

    @Test fun allTrafficStorageIsExcludedFromBackupsAndLegacyDataIsRetired() {
        reset()
        val legacy = context.getDatabasePath(InspectorDatabase.DATABASE_NAME)
        legacy.parentFile!!.mkdirs()
        legacy.writeText("legacy diagnostic capture")
        val oldPayload = File(context.filesDir, InspectorDatabase.PAYLOAD_DIR_NAME).apply { mkdirs() }
        File(oldPayload, "legacy.req").writeText("legacy synthetic secret")
        TransactionStore(context).use {
            assertTrue(StoragePaths.database(context).canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + File.separator))
            val id = it.insert(Transaction(requestDate = 1))
            it.storeRequestPayload(id, byteArrayOf(42))
            assertTrue(StoragePaths.payloads(context).canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + File.separator))
            assertFalse(legacy.exists()); assertFalse(oldPayload.exists())
        }
        reset()
    }

    @Test fun imageDimensionsAndAllocationRespectHardBudget() {
        val bitmap = Bitmap.createBitmap(3000, 3000, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); bitmap.recycle()
        assertTrue(out.size() < 250_000)
        val result = ImagePreviewDecoder.decode(out.toByteArray())!!
        try {
            assertTrue(maxOf(result.bitmap.width, result.bitmap.height) <= ImagePreviewDecoder.MAX_LONG_EDGE)
            assertTrue(result.bitmap.allocationByteCount.toLong() <= ImagePreviewDecoder.MAX_BITMAP_BYTES)
        } finally { result.bitmap.recycle() }
    }

    @Test fun corruptDatabaseExportReturnsNullAndPreservesTheCorruptFile() {
        reset()
        val path = StoragePaths.database(context)
        path.writeBytes(ByteArray(4096) { 0x7f })
        assertNull(ChuckestCollector(context, false).writeTransactions(context, null))
        assertTrue(path.exists())
        reset()
    }

    @Test fun largeHistoryProducesValidPartialHarWithinFileAndRowBudgets() {
        reset()
        TransactionStore(context).use { store ->
            repeat(520) { store.insert(Transaction(requestDate = it.toLong(), method = "GET", url = "https://example.invalid/$it", responseCode = 200, responseBody = "synthetic")) }
            val collector = ChuckestCollector(context, false)
            val uri = collector.writeTransactions(context, null, ExportFormat.HAR)!!
            val text = context.contentResolver.openInputStream(uri)!!.use { it.bufferedReader().readText() }
            assertTrue(text.toByteArray().size <= ExportFiles.MAX_EXPORT_BYTES)
            val log = JSONObject(text).getJSONObject("log")
            assertEquals(500, log.getJSONArray("entries").length())
            assertTrue(log.getJSONObject("_chuckest").getBoolean("partial"))
            assertEquals("https://example.invalid/519", log.getJSONArray("entries").getJSONObject(0).getJSONObject("request").getString("url"))
        }
        reset()
    }

    @Test fun exportCacheEnforcesAggregateFileAndByteLimits() {
        val directory = ExportFiles.exportDir(context)
        directory.listFiles().orEmpty().forEach { it.delete() }
        repeat(20) { assertNotNull(ExportFiles.writeExport(context, "synthetic-$it", "cache_test")) }
        val files = directory.listFiles().orEmpty()
        assertTrue(files.size <= ExportFiles.MAX_CACHE_FILES)
        assertTrue(files.sumOf { it.length() } <= ExportFiles.MAX_CACHE_BYTES)
    }
}
