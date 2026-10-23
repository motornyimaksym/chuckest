package dev.chuckest.internal.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import dev.chuckest.internal.collection.TransactionWriter
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.model.TransactionTuple
import dev.chuckest.internal.support.HeadersJson
import java.io.File

/**
 * Synchronous storage operations over [InspectorDatabase].
 *
 * Concurrency: every operation runs on the calling thread and holds the
 * SQLite database lock; the capture queue serializes writers upstream
 * and is a separate concern. Disk I/O must never happen on the main thread.
 * Cursors and file streams are always closed via `use`; deletion removes rows
 * and their payload files together, and [cleanupOrphanPayloads] removes files
 * left behind by a crash between row commit and file commit (F031).
 */
internal class TransactionStore(context: Context) : TransactionWriter, java.io.Closeable {

    internal val db: InspectorDatabase = InspectorDatabase(context)
    private val payloadDir: File =
        StoragePaths.payloads(context)

    private val lease = StorageSessions.acquire(context) {
        db.readableDatabase
        cleanupOrphanPayloads()
    }
    private var closed = false

    internal val logicalIds: java.util.concurrent.atomic.AtomicLong
    init {
        try {
            db.readableDatabase
            logicalIds = StorageSessions.ids(context, maxId())
        } catch (failure: Throwable) {
            lease.close()
            db.close()
            throw failure
        }
    }

    /** Inserts metadata; returns the generated row id. */
    fun insert(transaction: Transaction): Long {
        check(transaction.id == 0L) {
            "insert requires a fresh transaction (id == 0), was ${transaction.id}"
        }
        return db.writableDatabase.insert(
            InspectorDatabase.TABLE, null, transaction.toValues()
        )
    }

    /** Replaces the row for [transaction.id]; the row must already exist. */
    fun update(transaction: Transaction) {
        check(transaction.id != 0L) { "update requires a persisted transaction id" }
        val updated = db.writableDatabase.update(
            InspectorDatabase.TABLE,
            transaction.toValues(),
            "id = ?",
            arrayOf(transaction.id.toString()),
        )
        check(updated == 1) { "update matched $updated rows for id=${transaction.id}" }
    }

    /**
     * Collector insert (F023, F026): creates the row for an assigned logical
     * id. A row that is already terminal is never clobbered, and a duplicate
     * request event on a pending row refreshes request-side columns only —
     * response fields are never touched by an insert.
     */
    override fun insertRequest(transaction: Transaction): Boolean {
        check(transaction.id != 0L) { "insertRequest requires an assigned logical id" }
        val existing = getById(transaction.id)
        if (existing == null) {
            val inserted = db.writableDatabase.insert(
                InspectorDatabase.TABLE,
                null,
                transaction.toValues().apply { put("id", transaction.id) },
            )
            check(inserted == transaction.id) {
                "insertRequest assigned id=$inserted, expected ${transaction.id}"
            }
            return true
        }
        if (existing.status != Transaction.Status.Requested) return false
        return db.writableDatabase.update(
            InspectorDatabase.TABLE,
            transaction.toRequestValues(),
            "id = ?",
            arrayOf(transaction.id.toString()),
        ) == 1
    }

    /**
     * Request-side captured-body update (F007/F008/F024). Runs before the
     * terminal transition: persists the bounded raw capture as the request
     * payload file and stores the decoded display text + encoded flag. A row
     * that already reached a terminal state is left untouched, so a late
     * capture event cannot clobber a committed row.
     */
    override fun applyRequestBody(
        id: Long,
        bodyText: String?,
        isEncoded: Boolean,
        rawBytes: ByteArray?,
    ): Boolean {
        check(id != 0L) { "applyRequestBody requires an assigned logical id" }
        val existing = getById(id) ?: return false
        if (existing.status != Transaction.Status.Requested) return false
        if (rawBytes != null && rawBytes.isNotEmpty()) {
            storePayload(id, "req", rawBytes)
        }
        val updated = db.writableDatabase.update(
            InspectorDatabase.TABLE,
            ContentValues().apply {
                put("requestBody", bodyText)
                put("isRequestBodyEncoded", if (isEncoded) 1L else 0L)
            },
            "id = ?",
            arrayOf(id.toString()),
        )
        return updated == 1
    }

    /**
     * Terminal transition (F026): applies response/error fields for an
     * assigned logical id. Response-side columns only — request columns are
     * never touched. A row that already reached a terminal state (Complete
     * or Failed) is left untouched so a late duplicate event cannot
     * overwrite the final state. Returns `false` when no row exists (a
     * response event with no committed request is dropped, as upstream).
     */
    override fun applyResponse(transaction: Transaction, rawBytes: ByteArray?): Boolean {
        check(transaction.id != 0L) { "applyResponse requires an assigned logical id" }
        val existing = getById(transaction.id) ?: return false
        if (existing.status != Transaction.Status.Requested) return false
        val values = transaction.toResponseValues()
        // Persist the bounded raw response payload (F010/F024).
        if (rawBytes != null && rawBytes.isNotEmpty()) {
            val path = storePayloadFile(transaction.id, "resp", rawBytes)
            values.put("responseRawPath", path)
        }
        val updated = db.writableDatabase.update(
            InspectorDatabase.TABLE,
            values,
            "id = ?",
            arrayOf(transaction.id.toString()),
        )
        return updated == 1
    }

    /** Highest row id, or 0 when the table is empty (logical-id seeding). */
    override fun maxId(): Long =
        withWindow(db.readableDatabase.rawQuery(
            "SELECT COALESCE(MAX(id), 0) FROM ${InspectorDatabase.TABLE}",
            null,
        )) { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }

    fun getById(id: Long): Transaction? =
        withWindow(db.readableDatabase.rawQuery(
            "SELECT * FROM ${InspectorDatabase.TABLE} WHERE id = ?",
            arrayOf(id.toString()),
        )) { cursor ->
            if (cursor.moveToFirst()) cursor.toTransaction() else null
        }

    /** All rows, newest first (requestDate DESC, then id DESC). */
    fun getAll(): List<Transaction> =
        withWindow(db.readableDatabase.rawQuery(
            "SELECT * FROM ${InspectorDatabase.TABLE} ORDER BY requestDate DESC, id DESC",
            null,
        )) { cursor ->
            cursor.mapAll { it.toTransaction() }
        }

    /**
     * Lightweight list projection (: bodies never enter the list query).
     * Newest first.
     */
    fun listMetadata(): List<TransactionTuple> =
        withWindow(db.readableDatabase.rawQuery(
            "SELECT $LIST_COLUMNS FROM ${InspectorDatabase.TABLE} " +
                "ORDER BY requestDate DESC, id DESC",
            null,
        )) { cursor ->
            cursor.mapAll { it.toTuple() }
        }

    /**
     * Filtered list projection for the inspector search box (F033).
     *
     * `codePrefix` is a decimal [responseCode] prefix with the pinned
     * upstream semantics: `"2"` matches 200-299, `"20"` matches 200-209,
     * `"404"` matches exactly 404. Implemented as a bound
     * `CAST(responseCode AS TEXT) LIKE '<prefix>%'` pattern; rows without a
     * response code (pending/failed) cannot match a code filter. Single
     * digit prefixes therefore keep the status-class behavior.
     *
     * `textQuery` is a substring search that matches either the path or the
     * detected GraphQL operation name (parity with the upstream single text
     * search); SQLite `LIKE` is case-insensitive for ASCII by platform
     * default. `%`/`_`/`\` in the user query are escaped, never treated as
     * LIKE metacharacters.
     *
     * The search mirrors the pinned upstream DAO's single-query shape, which
     * always ANDs a `responseCode LIKE` term: a text query therefore matches
     * only rows that have a response code (pending/failed rows never appear
     * in text results), while a code-only query matches codes by prefix.
     * User input only ever travels as bound `?` arguments — it is never
     * interpolated into the SQL string.
     */
    fun listFiltered(codePrefix: String?, textQuery: String?): List<TransactionTuple> {
        val where = StringBuilder()
        val args = mutableListOf<String>()
        val codeLike: String? = when {
            codePrefix != null -> escapeLikeMetas(codePrefix) + "%"
            // Upstream single-search shape: a text query still carries
            // `responseCode LIKE '%'`, so pending/failed rows (NULL code)
            // never match a text search (F033 reference semantics).
            textQuery != null -> "%"
            else -> null
        }
        if (codeLike != null) {
            where.append("CAST(responseCode AS TEXT) LIKE ? ESCAPE '\\'")
            args += codeLike
        }
        if (textQuery != null) {
            if (where.isNotEmpty()) where.append(" AND ")
            // Parity with the upstream DAO: one text query matches either
            // the path or the GraphQL operation name.
            where.append("(path LIKE ? ESCAPE '\\' OR graphQlOperationName LIKE ? ESCAPE '\\')")
            val like = escapeLike(textQuery)
            args += like
            args += like
        }
        val sql = "SELECT $LIST_COLUMNS FROM ${InspectorDatabase.TABLE} " +
            (if (where.isEmpty()) "" else "WHERE $where ") +
            "ORDER BY requestDate DESC, id DESC"
        return withWindow(db.readableDatabase.rawQuery(sql, args.toTypedArray())) { cursor ->
            cursor.mapAll { it.toTuple() }
        }
    }

    /** Exports complete rows with requestDate >= [timestamp] (F055 query shape). */
    fun getAfterTimestamp(timestamp: Long): List<Transaction> =
        withWindow(db.readableDatabase.rawQuery(
            "SELECT * FROM ${InspectorDatabase.TABLE} " +
                "WHERE requestDate >= ? ORDER BY requestDate DESC, id DESC",
            arrayOf(timestamp.toString()),
        )) { cursor ->
            cursor.mapAll { it.toTransaction() }
        }

    fun getSelected(ids: Collection<Long>): List<Transaction> {
        if (ids.isEmpty()) return emptyList()
        val placeholders = ids.joinToString(",") { "?" }
        return withWindow(db.readableDatabase.rawQuery(
            "SELECT * FROM ${InspectorDatabase.TABLE} WHERE id IN ($placeholders) " +
                "ORDER BY requestDate DESC, id DESC",
            ids.map { it.toString() }.toTypedArray(),
        )) { cursor ->
            cursor.mapAll { it.toTransaction() }
        }
    }

    data class ExportCursor(val date: Long, val id: Long)
    data class ExportRow(val cursor: ExportCursor, val transaction: Transaction?)

    /** Oversized rows are represented by a key only, never loaded into a CursorWindow. */
    fun exportPage(snapshotId: Long, after: ExportCursor?, startTimestamp: Long?, ids: Collection<Long>?, limit: Int): List<ExportRow> {
        require(limit in 1..8 && (ids == null || ids.size <= 500))
        val conditions = mutableListOf("id <= ?")
        val args = mutableListOf(snapshotId.toString())
        if (after != null) {
            conditions += "(COALESCE(requestDate, 0) < ? OR (COALESCE(requestDate, 0) = ? AND id < ?))"
            args += listOf(after.date.toString(), after.date.toString(), after.id.toString())
        }
        if (startTimestamp != null) { conditions += "requestDate >= ?"; args += startTimestamp.toString() }
        if (ids != null) {
            if (ids.isEmpty()) return emptyList()
            conditions += "id IN (${ids.joinToString(",") { "?" }})"
            args += ids.map { it.toString() }
        }
        val columns = EXPORT_COLUMNS.split(", ")
        val safe = EXPORT_TEXT_COLUMNS.joinToString(" + ") { "COALESCE(length($it), 0)" } + " <= 700000"
        val projection = columns.joinToString(", ") {
            when {
                it == "responseImage" -> "NULL AS responseImage"
                it in EXPORT_TEXT_COLUMNS -> "CASE WHEN $safe THEN $it ELSE NULL END AS $it"
                else -> it
            }
        }
        return withWindow(db.readableDatabase.rawQuery(
            "SELECT $projection, CASE WHEN $safe THEN 0 ELSE 1 END AS oversized FROM ${InspectorDatabase.TABLE} " +
                "WHERE ${conditions.joinToString(" AND ")} ORDER BY COALESCE(requestDate, 0) DESC, id DESC LIMIT $limit",
            args.toTypedArray(),
        )) { cursor -> cursor.mapAll {
            ExportRow(ExportCursor(it.getLong(1), it.getLong(0)), if (it.getInt(33) == 0) it.toTransaction() else null)
        } }
    }

    /** Deletes every row and its payload files. Returns removed row count. */
    fun deleteAll(): Int {
        val deleted = db.writableDatabase.delete(InspectorDatabase.TABLE, null, null)
        payloadDir.listFiles().orEmpty().forEach { it.delete() }
        return deleted
    }

    /** Deletes the selected rows and their payload files. Returns removed count. */
    fun deleteSelected(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        val selected = getSelected(ids)
        val placeholders = ids.joinToString(",") { "?" }
        val deleted = db.writableDatabase.delete(
            InspectorDatabase.TABLE,
            "id IN ($placeholders)",
            ids.map { it.toString() }.toTypedArray(),
        )
        selected.forEach { deletePayloadFiles(it) }
        return deleted
    }

    /** Retention: removes rows with requestDate <= [threshold] (F027 cutoff). */
    override fun deleteBefore(threshold: Long): Int {
        var total = 0
        while (true) {
            val expired = withWindow(db.readableDatabase.rawQuery(
                "SELECT id, requestRawPath, responseRawPath FROM ${InspectorDatabase.TABLE} WHERE requestDate <= ? LIMIT 500",
                arrayOf(threshold.toString()),
            )) { cursor -> cursor.mapAll { Triple(it.getLong(0), it.getString(1), it.getString(2)) } }
            if (expired.isEmpty()) return total
            total += db.writableDatabase.delete(InspectorDatabase.TABLE,
                "id IN (${expired.joinToString(",") { "?" }})", expired.map { it.first.toString() }.toTypedArray())
            expired.forEach { (_, request, response) ->
                listOfNotNull(request, response).forEach { File(payloadDir, it).delete() }
            }
        }
    }

    /**
     * Stores raw captured bytes for a persisted row, staged through a
     * temp file and renamed into place (ARCHITECTURE: staged temp asset →
     * rename → SQLite reference). Returns the relative file name.
     */
    fun storeRequestPayload(id: Long, bytes: ByteArray): String = storePayload(id, "req", bytes)

    fun storeResponsePayload(id: Long, bytes: ByteArray): String = storePayload(id, "resp", bytes)

    /** Reads the raw payload referenced by [relativePath]; null when absent. */
    fun readPayload(relativePath: String?): ByteArray? {
        if (relativePath.isNullOrBlank()) return null
        val file = File(payloadDir, relativePath)
        if (!file.isFile) return null
        return file.readBytes()
    }

    /** Removes payload files without a matching row (crash cleanup, F031). */
    private fun cleanupOrphanPayloads(): Int {
        if (!payloadDir.exists()) return 0
        val known =
            withWindow(db.readableDatabase.rawQuery(
                "SELECT requestRawPath, responseRawPath FROM ${InspectorDatabase.TABLE}",
                null,
            )) { cursor ->
                buildSet {
                    while (cursor.moveToNext()) {
                        cursor.getString(0)?.let { add(it) }
                        cursor.getString(1)?.let { add(it) }
                    }
                }
            }
        var removed = 0
        payloadDir.listFiles().orEmpty().forEach { file ->
            if (file.isFile && (file.name.startsWith(".tmp-") || file.name !in known)) {
                if (file.delete()) removed++
            }
        }
        return removed
    }

    override fun close() {
        if (closed) return
        closed = true
        try { db.close() } finally { lease.close() }
    }

    /**
     * Writes raw payload bytes to a staged temp file and renames into place.
     * Returns the relative file name. Does NOT update the DB column —
     * the caller is responsible for that (used by [applyResponse] which
     * sets `responseRawPath` in the same update statement).
     */
    private fun storePayloadFile(id: Long, kind: String, bytes: ByteArray): String {
        check(getById(id) != null) { "payload store requires a persisted row id=$id" }
        if (!payloadDir.exists()) check(payloadDir.mkdirs()) { "cannot create payload dir" }
        val name = "tx_$id.$kind"
        val finalFile = File(payloadDir, name)
        val temp = File(payloadDir, ".tmp-$name")
        temp.writeBytes(bytes)
        if (!temp.renameTo(finalFile)) {
            temp.copyTo(finalFile, overwrite = true)
            check(finalFile.length() == bytes.size.toLong()) { "payload $name shorter than source" }
            temp.delete()
        }
        return name
    }

    private fun storePayload(id: Long, kind: String, bytes: ByteArray): String {
        check(getById(id) != null) { "payload store requires a persisted row id=$id" }
        if (!payloadDir.exists()) check(payloadDir.mkdirs()) { "cannot create payload dir" }
        val name = "tx_$id.$kind"
        val finalFile = File(payloadDir, name)
        val temp = File(payloadDir, ".tmp-$name")
        temp.writeBytes(bytes)
        if (!temp.renameTo(finalFile)) {
            // Cross-device/failed rename fallback: copy then verify.
            temp.copyTo(finalFile, overwrite = true)
            check(finalFile.length() == bytes.size.toLong()) { "payload $name shorter than source" }
            temp.delete()
        }
        val column = if (kind == "req") "requestRawPath" else "responseRawPath"
        check(
            db.writableDatabase.update(
                InspectorDatabase.TABLE,
                ContentValues().apply { put(column, name) },
                "id = ?",
                arrayOf(id.toString()),
            ) == 1
        ) { "payload reference update failed for id=$id" }
        return name
    }

    private fun deletePayloadFiles(transaction: Transaction) {
        listOf(transaction.requestRawPath, transaction.responseRawPath).forEach { name ->
            if (name != null) File(payloadDir, name).delete()
        }
    }

    /** LIKE pattern with `%`/`_`/`\` in the query escaped. */
    private fun escapeLike(query: String): String =
        "%" + escapeLikeMetas(query) + "%"

    /** Escapes LIKE metacharacters without adding wildcards. */
    private fun escapeLikeMetas(query: String): String =
        query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun Transaction.toRequestValues(): ContentValues =
        ContentValues().apply {
            put("requestDate", requestDate)
            put("protocol", protocol)
            put("method", method)
            put("url", url)
            put("hostIp", hostIp)
            put("host", host)
            put("path", path)
            put("scheme", scheme)
            put("requestPayloadSize", requestPayloadSize)
            put("requestContentType", requestContentType)
            put("requestHeaders", requestHeaders?.let(HeadersJson::encode))
            put("requestHeadersSize", requestHeadersSize)
            put("requestBody", requestBody)
            put("isRequestBodyEncoded", if (isRequestBodyEncoded) 1L else 0L)
            put("requestRawPath", requestRawPath)
            put("graphQlDetected", if (graphQlDetected) 1L else 0L)
            put("graphQlOperationName", graphQlOperationName)
        }

    private fun Transaction.toResponseValues(): ContentValues =
        ContentValues().apply {
            put("protocol", protocol)
            put("hostIp", hostIp)
            put("responseTlsVersion", responseTlsVersion)
            put("responseCipherSuite", responseCipherSuite)
            put("responseDate", responseDate)
            put("tookMs", tookMs)
            put("responseCode", responseCode?.toLong())
            put("responseMessage", responseMessage)
            put("error", error)
            put("responsePayloadSize", responsePayloadSize)
            put("responseContentType", responseContentType)
            put("responseHeaders", responseHeaders?.let(HeadersJson::encode))
            put("responseHeadersSize", responseHeadersSize)
            put("responseBody", responseBody)
            put("isResponseBodyEncoded", if (isResponseBodyEncoded) 1L else 0L)
            put("responseRawPath", responseRawPath)
            put("responseImage", responseImageData)
            put("graphQlDetected", if (graphQlDetected) 1L else 0L)
            put("graphQlOperationName", graphQlOperationName)
        }

    private fun Transaction.toValues(): ContentValues =
        ContentValues().apply {
            put("requestDate", requestDate)
            put("responseDate", responseDate)
            put("tookMs", tookMs)
            put("protocol", protocol)
            put("method", method)
            put("url", url)
            put("hostIp", hostIp)
            put("host", host)
            put("path", path)
            put("scheme", scheme)
            put("responseTlsVersion", responseTlsVersion)
            put("responseCipherSuite", responseCipherSuite)
            put("requestPayloadSize", requestPayloadSize)
            put("requestContentType", requestContentType)
            put("requestHeaders", requestHeaders?.let(HeadersJson::encode))
            put("requestHeadersSize", requestHeadersSize)
            put("requestBody", requestBody)
            put("isRequestBodyEncoded", if (isRequestBodyEncoded) 1L else 0L)
            put("requestRawPath", requestRawPath)
            put("responseCode", responseCode?.toLong())
            put("responseMessage", responseMessage)
            put("error", error)
            put("responsePayloadSize", responsePayloadSize)
            put("responseContentType", responseContentType)
            put("responseHeaders", responseHeaders?.let(HeadersJson::encode))
            put("responseHeadersSize", responseHeadersSize)
            put("responseBody", responseBody)
            put("isResponseBodyEncoded", if (isResponseBodyEncoded) 1L else 0L)
            put("responseRawPath", responseRawPath)
            put("responseImage", responseImageData)
            put("graphQlDetected", if (graphQlDetected) 1L else 0L)
            put("graphQlOperationName", graphQlOperationName)
        }

    /** Maps a `SELECT *` row in declared table column order. */
    private fun Cursor.toTransaction(): Transaction =
        Transaction(
            id = getLong(0),
            requestDate = getString(1)?.toLong(),
            responseDate = getString(2)?.toLong(),
            tookMs = getString(3)?.toLong(),
            protocol = getString(4),
            method = getString(5),
            url = getString(6),
            hostIp = getString(7),
            host = getString(8),
            path = getString(9),
            scheme = getString(10),
            responseTlsVersion = getString(11),
            responseCipherSuite = getString(12),
            requestPayloadSize = getString(13)?.toLong(),
            requestContentType = getString(14),
            requestHeaders = getString(15)?.let(HeadersJson::decode),
            requestHeadersSize = getString(16)?.toLong(),
            requestBody = getString(17),
            isRequestBodyEncoded = getLong(18) != 0L,
            requestRawPath = getString(19),
            responseCode = getString(20)?.toInt(),
            responseMessage = getString(21),
            error = getString(22),
            responsePayloadSize = getString(23)?.toLong(),
            responseContentType = getString(24),
            responseHeaders = getString(25)?.let(HeadersJson::decode),
            responseHeadersSize = getString(26)?.toLong(),
            responseBody = getString(27),
            isResponseBodyEncoded = getLong(28) != 0L,
            responseRawPath = getString(29),
            responseImageData = getBlob(30),
            graphQlDetected = getLong(31) != 0L,
            graphQlOperationName = getString(32),
        )

    /** Maps the 14-column [LIST_COLUMNS] projection. */
    private fun Cursor.toTuple(): TransactionTuple =
        TransactionTuple(
            id = getLong(0),
            requestDate = getString(1)?.toLong(),
            tookMs = getString(2)?.toLong(),
            protocol = getString(3),
            method = getString(4),
            host = getString(5),
            path = getString(6),
            scheme = getString(7),
            responseCode = getString(8)?.toInt(),
            requestPayloadSize = getString(9)?.toLong(),
            responsePayloadSize = getString(10)?.toLong(),
            error = getString(11),
            graphQlDetected = getLong(12) != 0L,
            graphQlOperationName = getString(13),
        )

    private inline fun <T> Cursor.mapAll(transform: (Cursor) -> T): List<T> {
        val out = mutableListOf<T>()
        while (moveToNext()) out += transform(this)
        return out
    }

    private inline fun <T> withWindow(cursor: Cursor, block: (Cursor) -> T): T =
        cursor.use { block(it) }

    private companion object {
        const val EXPORT_COLUMNS = "id, requestDate, responseDate, tookMs, protocol, method, url, hostIp, host, path, scheme, responseTlsVersion, responseCipherSuite, requestPayloadSize, requestContentType, requestHeaders, requestHeadersSize, requestBody, isRequestBodyEncoded, requestRawPath, responseCode, responseMessage, error, responsePayloadSize, responseContentType, responseHeaders, responseHeadersSize, responseBody, isResponseBodyEncoded, responseRawPath, responseImage, graphQlDetected, graphQlOperationName"
        val EXPORT_TEXT_COLUMNS = setOf("protocol", "method", "url", "hostIp", "host", "path", "scheme", "responseTlsVersion", "responseCipherSuite", "requestContentType", "requestHeaders", "requestBody", "responseMessage", "error", "responseContentType", "responseHeaders", "responseBody", "graphQlOperationName")
        const val LIST_COLUMNS =
            "id, requestDate, tookMs, protocol, method, host, path, scheme, responseCode, " +
                "requestPayloadSize, responsePayloadSize, error, graphQlDetected, graphQlOperationName"
    }
}
