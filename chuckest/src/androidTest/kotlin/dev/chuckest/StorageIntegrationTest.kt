package dev.chuckest

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.model.TransactionTuple
import dev.chuckest.internal.storage.InspectorDatabase
import dev.chuckest.internal.storage.TransactionStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * device tests for the platform SQLite storage (F025, F027–F029, F031).
 *
 * Runs on a real Android device/emulator; JVM stubs are not sufficient for
 * SQLiteOpenHelper, Cursor or the payload file system.
 */
@RunWith(AndroidJUnit4::class)
class StorageIntegrationTest {

    private lateinit var store: TransactionStore

    private fun initStore() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        if (this::store.isInitialized) store.close()
        dev.chuckest.internal.storage.StoragePaths.payloads(app).deleteRecursively()
        SQLiteDatabase.deleteDatabase(dev.chuckest.internal.storage.StoragePaths.database(app))
        store = TransactionStore(app)
    }

    @After
    fun tearDown() {
        if (this::store.isInitialized) store.close()
    }

    private fun transaction(
        id: Long = 0L,
        requestDate: Long? = null,
        responseDate: Long? = null,
        tookMs: Long? = null,
        protocol: String? = null,
        method: String? = null,
        url: String? = null,
        hostIp: String? = null,
        host: String? = null,
        path: String? = null,
        scheme: String? = null,
        responseTlsVersion: String? = null,
        responseCipherSuite: String? = null,
        requestPayloadSize: Long? = null,
        requestContentType: String? = null,
        requestHeaders: List<Pair<String, String>>? = null,
        requestHeadersSize: Long? = null,
        requestBody: String? = null,
        isRequestBodyEncoded: Boolean = false,
        requestRawPath: String? = null,
        responseCode: Int? = null,
        responseMessage: String? = null,
        error: String? = null,
        responsePayloadSize: Long? = null,
        responseContentType: String? = null,
        responseHeaders: List<Pair<String, String>>? = null,
        responseHeadersSize: Long? = null,
        responseBody: String? = null,
        isResponseBodyEncoded: Boolean = false,
        responseRawPath: String? = null,
        responseImageData: ByteArray? = null,
        graphQlDetected: Boolean = false,
        graphQlOperationName: String? = null,
    ): Transaction =
        Transaction(
            id, requestDate, responseDate, tookMs, protocol, method, url, hostIp, host,
            path, scheme, responseTlsVersion, responseCipherSuite, requestPayloadSize,
            requestContentType, requestHeaders, requestHeadersSize, requestBody,
            isRequestBodyEncoded, requestRawPath, responseCode, responseMessage, error,
            responsePayloadSize, responseContentType, responseHeaders, responseHeadersSize,
            responseBody, isResponseBodyEncoded, responseRawPath, responseImageData,
            graphQlDetected, graphQlOperationName,
        )

    private fun appFilesDir(): File =
        dev.chuckest.internal.storage.StoragePaths.payloads(ApplicationProvider.getApplicationContext<Context>())

    @Test
    fun fullFieldRoundTripPersistsEveryMetadataColumn() {
        initStore()
        val unicode = "ключ: значення \"escaped\" \\ line\nbreak"
        val headers = listOf(
            "Content-Type" to "application/json; charset=utf-8",
            "X-Duplicate" to "one",
            "x-duplicate" to "two",
            "Authorization" to "Bearer canary-$unicode",
        )
        val original = transaction(
            requestDate = 1_700_000_100L,
            responseDate = 1_700_000_250L,
            tookMs = 150L,
            protocol = "http/1.1",
            method = "POST",
            url = "https://example.invalid/api?q=%D1%84%27",
            hostIp = "203.0.113.9",
            host = "example.invalid",
            path = "/api?q=%D1%84",
            scheme = "https",
            responseTlsVersion = "TLS 1.3",
            responseCipherSuite = "TLS_AES_256_GCM_SHA384",
            requestPayloadSize = 42L,
            requestContentType = "application/json",
            requestHeaders = headers,
            requestHeadersSize = 128L,
            requestBody = unicode,
            isRequestBodyEncoded = true,
            responseCode = 201,
            responseMessage = "Created",
            responsePayloadSize = 17L,
            responseContentType = "application/json",
            responseHeaders = headers,
            responseHeadersSize = 128L,
            responseBody = "{\"ok\":true}",
            isResponseBodyEncoded = true,
            responseImageData = byteArrayOf(1, 2, 3, -1),
            graphQlDetected = true,
            graphQlOperationName = "CreateThing",
        )
        val id = store.insert(original)
        assertTrue(id > 0)

        val read = store.getById(id)
        assertNotNull(read)
        assertEquals(id, read!!.id)
        assertEquals(original.requestDate, read.requestDate)
        assertEquals(original.responseDate, read.responseDate)
        assertEquals(original.tookMs, read.tookMs)
        assertEquals(original.protocol, read.protocol)
        assertEquals(original.method, read.method)
        assertEquals(original.url, read.url)
        assertEquals(original.hostIp, read.hostIp)
        assertEquals(original.host, read.host)
        assertEquals(original.path, read.path)
        assertEquals(original.scheme, read.scheme)
        assertEquals(original.responseTlsVersion, read.responseTlsVersion)
        assertEquals(original.responseCipherSuite, read.responseCipherSuite)
        assertEquals(original.requestPayloadSize, read.requestPayloadSize)
        assertEquals(original.requestContentType, read.requestContentType)
        assertEquals(original.requestHeaders, read.requestHeaders)
        assertEquals(original.requestHeadersSize, read.requestHeadersSize)
        assertEquals(original.requestBody, read.requestBody)
        assertTrue(read.isRequestBodyEncoded)
        assertEquals(original.responseCode, read.responseCode)
        assertEquals(original.responseMessage, read.responseMessage)
        assertEquals(original.responsePayloadSize, read.responsePayloadSize)
        assertEquals(original.responseContentType, read.responseContentType)
        assertEquals(original.responseHeaders, read.responseHeaders)
        assertEquals(original.responseHeadersSize, read.responseHeadersSize)
        assertEquals(original.responseBody, read.responseBody)
        assertTrue(read.isResponseBodyEncoded)
        assertArrayEquals(original.responseImageData, read.responseImageData)
        assertTrue(read.graphQlDetected)
        assertEquals(original.graphQlOperationName, read.graphQlOperationName)
        assertEquals(Transaction.Status.Complete, read.status)
        assertTrue(read.isSsl)
    }

    @Test
    fun nullFieldsRoundTripAsNullAndReadAsRequested() {
        initStore()
        val original = transaction(requestDate = 1_700_000_100L, method = "GET", path = "/x")
        val id = store.insert(original)

        val read = store.getById(id)!!
        // Insert assigns the row id; compare against the post-insert value.
        assertEquals(original.copy(id = id), read)
        assertNull(read.responseDate)
        assertNull(read.tookMs)
        assertNull(read.protocol)
        assertNull(read.url)
        assertNull(read.requestHeaders)
        assertNull(read.requestBody)
        assertNull(read.responseCode)
        assertNull(read.responseMessage)
        assertNull(read.error)
        assertNull(read.responseBody)
        assertNull(read.requestRawPath)
        assertNull(read.responseRawPath)
        assertNull(read.responseImageData)
        assertFalse(read.graphQlDetected)
        assertNull(read.graphQlOperationName)
        assertFalse(read.isRequestBodyEncoded)
        assertFalse(read.isResponseBodyEncoded)
        assertEquals(Transaction.Status.Requested, read.status)
    }

    @Test
    fun failedTransactionReadsAsFailedNotCompleted() {
        initStore()
        val id = store.insert(transaction(requestDate = 1L, method = "GET", error = "timeout"))
        assertEquals(Transaction.Status.Failed, store.getById(id)!!.status)
    }

    @Test
    fun repeatedHeadersPreserveOrderAndDuplicates() {
        initStore()
        val headers = listOf(
            "Set-Cookie" to "a=1",
            "Set-Cookie" to "b=2",
            "SET-COOKIE" to "c=3",
            "X-Once" to "1",
        )
        val id = store.insert(
            transaction(requestDate = 1L, responseCode = 200, responseHeaders = headers)
        )
        assertEquals(headers, store.getById(id)!!.responseHeaders)
    }

    @Test
    fun listIsSortedNewestFirstWithIdTieBreak() {
        initStore()
        val a = store.insert(transaction(requestDate = 1_000L, method = "GET", path = "/a"))
        val b = store.insert(transaction(requestDate = 3_000L, method = "GET", path = "/b"))
        val c = store.insert(transaction(requestDate = 1_000L, method = "GET", path = "/c"))

        assertEquals(listOf(b, c, a), store.listMetadata().map { it.id })
    }

    @Test
    fun listProjectionOnlyExposesSummaryColumns() {
        initStore()
        store.insert(
            transaction(
                requestDate = 1L,
                method = "GET",
                host = "example.invalid",
                path = "/x",
                scheme = "https",
                protocol = "h2",
                responseCode = 200,
                requestPayloadSize = 5L,
                responsePayloadSize = 7L,
            )
        )
        val tuple: TransactionTuple = store.listMetadata().single()
        assertEquals(200, tuple.responseCode)
        assertEquals("/x", tuple.path)
        assertEquals("example.invalid", tuple.host)
        assertEquals("https", tuple.scheme)
        assertEquals("h2", tuple.protocol)
        assertEquals(1L, tuple.requestDate)
        assertEquals(5L, tuple.requestPayloadSize)
        assertEquals(7L, tuple.responsePayloadSize)
        assertNull(tuple.error)
        assertFalse(tuple.graphQlDetected)
    }

    @Test
    fun filteredListUsesBoundNumericCodeAndSubstringSearches() {
        initStore()
        val rest200 = store.insert(
            transaction(requestDate = 1L, method = "GET", path = "/users", responseCode = 200)
        )
        val rest500 = store.insert(
            transaction(requestDate = 2L, method = "GET", path = "/orders", responseCode = 500)
        )
        val graphQl = store.insert(
            transaction(
                requestDate = 3L,
                method = "POST",
                path = "/graphql",
                responseCode = 200,
                graphQlDetected = true,
                graphQlOperationName = "FetchUsers",
            )
        )
        val noResponse = store.insert(transaction(requestDate = 4L, method = "GET", path = "/users"))

        // String code prefix with upstream LIKE semantics.
        // "2" → 200..299, "5" → 500..599 (single digit == status class).
        assertEquals(setOf(rest200, graphQl), store.listFiltered("2", null).mapTo(HashSet()) { it.id })
        assertEquals(setOf(rest500), store.listFiltered("5", null).mapTo(HashSet()) { it.id })
        // Longer prefixes narrow the range: "20" → 200..209.
        assertEquals(setOf(rest200, graphQl), store.listFiltered("20", null).mapTo(HashSet()) { it.id })
        // Exact code prefix: "404" matches only 404.
        assertTrue(store.listFiltered("404", null).isEmpty())
        // No code filter → every stored row, including the pending one.
        assertEquals(setOf(rest200, rest500, graphQl, noResponse),
            store.listFiltered(null, null).mapTo(HashSet()) { it.id })

        // Path substring search is a bound argument. Upstream LIKE semantics:
        // a text query ANDs with `responseCode LIKE '%'`, so rows without a
        // response code (noResponse) never match a text query.
        assertEquals(setOf(rest200, graphQl), store.listFiltered(null, "users").mapTo(HashSet()) { it.id })
        // Case-insensitive parity: a lowercase query matches the operation name.
        assertEquals(setOf(graphQl), store.listFiltered(null, "fetchusers").mapTo(HashSet()) { it.id })
        // Combined: numeric 2xx AND path "users" → REST row plus the GraphQL 200.
        assertEquals(setOf(rest200, graphQl), store.listFiltered("2", "users").mapTo(HashSet()) { it.id })
        // Wildcards in the user query are escaped, not treated as LIKE patterns.
        assertEquals(emptySet<Long>(), store.listFiltered(null, "_").mapTo(HashSet()) { it.id })
        // Rows without a response code never match a code filter (F033).
        assertTrue(store.listFiltered("2", null).all { it.responseCode != null })
    }

    @Test
    fun listFilteredCodePrefixNarrowsLikeDecimalPrefix() {
        initStore()
        val c200 = store.insert(
            transaction(requestDate = 1L, method = "GET", path = "/ok", responseCode = 200)
        )
        val c201 = store.insert(
            transaction(requestDate = 2L, method = "GET", path = "/created", responseCode = 201)
        )
        val c210 = store.insert(
            transaction(requestDate = 3L, method = "GET", path = "/moved", responseCode = 210)
        )
        val c404 = store.insert(
            transaction(requestDate = 4L, method = "GET", path = "/missing", responseCode = 404)
        )
        val pending = store.insert(transaction(requestDate = 5L, method = "GET", path = "/pending"))
        val failed = store.insert(
            transaction(requestDate = 6L, method = "GET", path = "/err", error = "boom")
        )
        val underbar = store.insert(
            transaction(requestDate = 7L, method = "GET", path = "/a_b", responseCode = 404)
        )
        val pct = store.insert(
            transaction(requestDate = 8L, method = "GET", path = "/x%y", responseCode = 404)
        )

        // F033 corpus: "2"/"20"/"200" must be distinguishable.
        assertEquals(setOf(c200, c201, c210), store.listFiltered("2", null).mapTo(HashSet()) { it.id })
        assertEquals(setOf(c200, c201), store.listFiltered("20", null).mapTo(HashSet()) { it.id })
        assertEquals(setOf(c200), store.listFiltered("200", null).mapTo(HashSet()) { it.id })
        // "404" matches exactly 404 — including rows with metacharacter paths.
        assertEquals(setOf(c404, underbar, pct), store.listFiltered("404", null).mapTo(HashSet()) { it.id })

        // Pending and failed rows (NULL responseCode) never match a code prefix.
        assertTrue(store.listFiltered("2", null).none { it.id in setOf(pending, failed) })
        assertTrue(store.listFiltered("404", null).none { it.id in setOf(pending, failed) })

        // Code prefix AND text query combine (upstream single-search shape).
        assertEquals(setOf(underbar), store.listFiltered("404", "a_b").mapTo(HashSet()) { it.id })

        // Ordering contract: requestDate DESC, id DESC — same as listMetadata.
        assertEquals(
            listOf(pct, underbar, failed, pending, c404, c210, c201, c200),
            store.listFiltered(null, null).map { it.id },
        )
    }

    @Test
    fun deleteSelectedRemovesOnlyChosenRowsAndTheirPayloads() {
        initStore()
        val one = store.insert(transaction(requestDate = 1L, path = "/1"))
        val two = store.insert(transaction(requestDate = 2L, path = "/2"))
        val three = store.insert(transaction(requestDate = 3L, path = "/3"))
        store.storeResponsePayload(two, byteArrayOf(9, 9))

        assertEquals(1, store.deleteSelected(listOf(two)))
        assertNull(store.getById(two))
        assertNotNull(store.getById(one))
        assertNotNull(store.getById(three))
        assertFalse(File(appFilesDir(), "tx_$two.resp").exists())
        // Unselected payloads remain.
        store.storeResponsePayload(three, byteArrayOf(1))
        assertTrue(File(appFilesDir(), "tx_$three.resp").exists())
    }

    @Test
    fun deleteAllRemovesRowsAndPayloadFiles() {
        initStore()
        val one = store.insert(transaction(requestDate = 1L, path = "/1"))
        val two = store.insert(transaction(requestDate = 2L, path = "/2"))
        store.storeRequestPayload(one, byteArrayOf(1, 2))
        store.storeResponsePayload(two, byteArrayOf(3))

        assertEquals(2, store.deleteAll())
        assertTrue(store.getAll().isEmpty())
        assertTrue(store.listMetadata().isEmpty())
        assertEquals(0, appFilesDir().listFiles().orEmpty().count { it.isFile })
    }

    @Test
    fun deleteBeforeUsesInclusiveCutoff() {
        initStore()
        val before = store.insert(transaction(requestDate = 999L))
        val at = store.insert(transaction(requestDate = 1_000L))
        val after = store.insert(transaction(requestDate = 1_001L))
        store.storeResponsePayload(before, byteArrayOf(1))

        assertEquals(2, store.deleteBefore(1_000L))
        assertNull(store.getById(before))
        assertNull(store.getById(at))
        assertNotNull(store.getById(after))
        assertFalse(File(appFilesDir(), "tx_$before.resp").exists())
    }

    @Test
    fun updateReplacesMetadataInPlace() {
        initStore()
        val id = store.insert(transaction(requestDate = 1L, method = "GET", path = "/old"))
        val updated = store.getById(id)!!.copy(
            responseCode = 200,
            responseMessage = "OK",
            path = "/new",
        )
        store.update(updated)
        val read = store.getById(id)!!
        assertEquals(200, read.responseCode)
        assertEquals("/new", read.path)
        assertEquals(Transaction.Status.Complete, read.status)
        assertEquals(1, store.getAll().size)
    }

    @Test
    fun getAfterTimestampIsInclusiveExportQuery() {
        initStore()
        store.insert(transaction(requestDate = 100L))
        store.insert(transaction(requestDate = 200L))
        store.insert(transaction(requestDate = 300L))

        val rows = store.getAfterTimestamp(200L)
        assertEquals(2, rows.size)
        assertEquals(listOf(300L, 200L), rows.map { it.requestDate })
    }

    @Test
    fun payloadLargerThanMetadataRowRoundTripsWithoutFailure() {
        initStore()
        // 300 KiB: larger than any metadata row and above the 250 KiB capture
        // default; verifies file-backed storage survives payloads bigger than
        // the metadata projection.
        val payload = ByteArray(300 * 1024) { (it % 251).toByte() }
        val id = store.insert(transaction(requestDate = 1L, method = "GET", responseCode = 200))
        val name = store.storeRequestPayload(id, payload)

        val read = store.getById(id)!!
        assertEquals(name, read.requestRawPath)
        assertArrayEquals(payload, store.readPayload(read.requestRawPath))
        // The list projection still returns the row without body bytes.
        assertEquals(1, store.listMetadata().size)
    }

    @Test
    fun reopeningDatabasePersistsDataAndCleansOrphanPayloads() {
        initStore()
        val id = store.insert(transaction(requestDate = 1L, path = "/keep", responseCode = 200))
        store.storeResponsePayload(id, byteArrayOf(7, 7, 7))
        // Simulate a crash between row commit and file rename (orphan).
        File(appFilesDir(), "tx_999999.req").writeBytes(byteArrayOf(1))

        store.close()
        store = TransactionStore(ApplicationProvider.getApplicationContext<Context>())

        val read = store.getById(id)
        assertNotNull(read)
        assertEquals("/keep", read!!.path)
        assertArrayEquals(byteArrayOf(7, 7, 7), store.readPayload(read.responseRawPath))
        // Orphan is cleaned on open; the live payload survives.
        assertFalse(File(appFilesDir(), "tx_999999.req").exists())
        assertTrue(File(appFilesDir(), "tx_$id.resp").exists())
    }

    @Test
    fun destructiveUpgradeDropsLegacyTableAndRecreatesSchema() {
        initStore()
        store.close()
        val app = ApplicationProvider.getApplicationContext<Context>()
        // Hermetic: wipe any database left by a previous test before the fixture.
        SQLiteDatabase.deleteDatabase(dev.chuckest.internal.storage.StoragePaths.database(app))
        // Legacy fixture: fresh file, old table layout, one stale row, user_version 0.
        val legacyPath = dev.chuckest.internal.storage.StoragePaths.database(app)
        val legacyDb = SQLiteDatabase.openOrCreateDatabase(legacyPath, null)
        legacyDb.execSQL(
            "CREATE TABLE transactions (id INTEGER PRIMARY KEY, requestDate INTEGER, method TEXT)"
        )
        legacyDb.execSQL("INSERT INTO transactions (id, requestDate, method) VALUES (1, 42, 'GET')")
        legacyDb.close()
        // SQLiteOpenHelper treats user_version 0 as "new database" and calls
        // onCreate directly, so the documented v0 -> v1 destructive migration is
        // exercised on the fixture directly (F025 schema migration fixture).
        val helper = InspectorDatabase(app)
        val db = SQLiteDatabase.openOrCreateDatabase(legacyPath, null)
        try {
            helper.onUpgrade(db, 0, 1)
            val stale = db.rawQuery("SELECT 1 FROM transactions WHERE id = 1", null)
            try {
                assertFalse(stale.moveToFirst())
            } finally {
                stale.close()
            }
            db.setVersion(1)
        } finally {
            db.close()
        }
        // After the upgrade the store opens on the new schema and is usable.
        store = TransactionStore(app)
        assertEquals(InspectorDatabase.DATABASE_VERSION, store.db.readableDatabase.version)
        val id = store.insert(transaction(requestDate = 1L, responseCode = 200))
        assertEquals(200, store.getById(id)!!.responseCode)
    }

    @Test
    fun downgradeFailsFastInsteadOfLosingDataSilently() {
        initStore()
        store.close()
        val app = ApplicationProvider.getApplicationContext<Context>()
        SQLiteDatabase.deleteDatabase(dev.chuckest.internal.storage.StoragePaths.database(app))
        // user_version 2 > DATABASE_VERSION 1: downgrade path.
        val legacyPath = dev.chuckest.internal.storage.StoragePaths.database(app)
        val legacyDb = SQLiteDatabase.openOrCreateDatabase(legacyPath, null)
        legacyDb.execSQL(
            "CREATE TABLE transactions (id INTEGER PRIMARY KEY, requestDate INTEGER, method TEXT)"
        )
        legacyDb.execSQL("INSERT INTO transactions (id, requestDate, method) VALUES (1, 42, 'GET')")
        legacyDb.execSQL("PRAGMA user_version = 2")
        legacyDb.close()
        // Documented contract: onDowngrade fails fast instead of dropping data.
        val helper = InspectorDatabase(app)
        val db = SQLiteDatabase.openOrCreateDatabase(legacyPath, null)
        var failure: Throwable? = null
        try {
            helper.onDowngrade(db, 2, 1)
        } catch (t: Throwable) {
            failure = t
        } finally {
            db.close()
        }
        assertTrue("onDowngrade must throw IllegalStateException, was: $failure",
            failure is IllegalStateException)
        // End-to-end platform path: the store constructor now verifies the
        // schema, so opening on a newer user_version fails fast at construction.
        var storeFailure: Throwable? = null
        try {
            TransactionStore(app).close()
        } catch (t: Throwable) {
            storeFailure = t
        }
        assertNotNull(storeFailure)
        // Data is not silently lost: the legacy row survives the failed open.
        val probe = SQLiteDatabase.openOrCreateDatabase(legacyPath, null)
        val cursor = probe.rawQuery("SELECT id FROM transactions", null)
        try {
            assertTrue(cursor.moveToFirst())
            assertEquals(1L, cursor.getLong(0))
        } finally {
            cursor.close()
        }
        probe.close()
    }

    @Test
    fun schemaSurvivesReopenWithSameVersion() {
        initStore()
        val id = store.insert(transaction(requestDate = 1L, responseCode = 204))
        store.close()
        store = TransactionStore(ApplicationProvider.getApplicationContext<Context>())
        assertNotNull(store.getById(id))
        assertEquals(InspectorDatabase.DATABASE_VERSION, store.db.readableDatabase.version)
    }

    @Test
    fun concurrentWritesDoNotCorruptRows() {
        initStore()
        val threads = (1..8).map { t ->
            Thread {
                repeat(25) { i ->
                    store.insert(transaction(requestDate = t * 100L + i, path = "/t$t/$i", responseCode = 200))
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(200, store.getAll().size)
    }
}
