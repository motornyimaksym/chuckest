package dev.chuckest.internal.export

import android.content.Context
import dev.chuckest.api.ExportFormat
import dev.chuckest.internal.storage.TransactionStore
import java.io.File
import java.io.InterruptedIOException

/** Snapshot/keyset pagination: memory is bounded independently of history size. */
internal object StreamingExporter {
    const val MAX_ROWS = 500
    const val MAX_SCANNED_ROWS = 1000
    const val PAGE_SIZE = 8
    private const val FOOTER_RESERVE = 512

    data class Result(val file: File, val exportedRows: Int, val partial: Boolean)

    fun export(
        context: Context,
        store: TransactionStore,
        format: ExportFormat,
        startTimestamp: Long? = null,
        selectedIds: Collection<Long>? = null,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): Result? {
        if (selectedIds != null && selectedIds.isEmpty()) return null
        val ids = selectedIds?.take(MAX_ROWS)
        val snapshot = store.maxId()
        val har = format == ExportFormat.HAR
        var exported = 0
        var scanned = 0
        var partial = selectedIds != null && selectedIds.size > MAX_ROWS
        var sawRow = false
        val file = ExportFiles.writeStream(context, "transactions", if (har) "har" else "log") { output ->
            var written = 0L
            fun emit(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                output.write(bytes)
                written += bytes.size
            }
            if (har) emit("{\"log\":{\"version\":\"1.2\",\"creator\":{\"name\":\"Chuckest\",\"version\":\"$EXPORT_CREATOR_VERSION\"},\"entries\":[")
            else emit("Chuckest HTTP transactions\n")
            var cursor: TransactionStore.ExportCursor? = null
            outer@ while (true) {
                if (cancelled()) throw InterruptedIOException("Export cancelled")
                val rows = store.exportPage(snapshot, cursor, startTimestamp, ids, PAGE_SIZE)
                if (rows.isEmpty()) break
                for (row in rows) {
                    sawRow = true
                    if (cancelled()) throw InterruptedIOException("Export cancelled")
                    if (scanned++ >= MAX_SCANNED_ROWS || exported >= MAX_ROWS) { partial = true; break@outer }
                    cursor = row.cursor
                    val transaction = row.transaction
                    if (transaction == null) { partial = true; continue }
                    val content = if (har) HarExporter.entryJson(transaction) else LogExporter.formatSingle(transaction) + "\n\n"
                    val bytes = content.toByteArray(Charsets.UTF_8)
                    val separator = if (har && exported > 0) 1 else 0
                    if (written + bytes.size + separator + FOOTER_RESERVE > ExportFiles.MAX_EXPORT_BYTES) {
                        partial = true
                        break@outer
                    }
                    if (separator != 0) emit(",")
                    output.write(bytes)
                    written += bytes.size
                    exported++
                }
                if (rows.size < PAGE_SIZE) break
            }
            if (har) emit("],\"_chuckest\":{\"partial\":$partial,\"exportedRows\":$exported}}}")
            else if (partial) emit("\n--- Partial export: row, entry, or byte budget reached ($exported rows exported) ---\n")
        } ?: return null
        if (!sawRow) { file.delete(); return null }
        return Result(file, exported, partial)
    }
}
