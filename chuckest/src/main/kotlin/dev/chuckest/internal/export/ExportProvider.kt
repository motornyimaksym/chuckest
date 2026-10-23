package dev.chuckest.internal.export

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Narrowly scoped, non-exported ContentProvider for export files (F055).
 *
 * Only files inside the app-private export cache directory are exposed; the
 * file name in the URI path is validated against the real directory contents,
 * so traversal/fake IDs cannot read arbitrary files. Read-only: openFile is
 * always MODE_READ_ONLY, and all mutations return 0/null (F056).
 *
 * Authority: `<applicationId>.chuckest.export.provider` (merged from the
 * library manifest's `${applicationId}` placeholder).
 */
internal class ExportProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
        val file = resolve(uri) ?: return null
        return mimeFor(file.name)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val file = resolve(uri) ?: return null
        val cursor = MatrixCursor(projection ?: DEFAULT_PROJECTION)
        val row = cursor.newRow()
        for (col in projection ?: DEFAULT_PROJECTION) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> row.add(col, file.name)
                OpenableColumns.SIZE -> row.add(col, file.length())
                else -> row.add(col, null)
            }
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = resolve(uri) ?: throw FileNotFoundException("Unknown export file: $uri")
        if (mode.contains("w")) {
            throw FileNotFoundException("Export provider is read-only")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    /**
     * Resolves [uri] to a file strictly inside the export cache directory.
     * The path must be exactly one safe file name (no separators, no "..").
     */
    private fun resolve(uri: Uri): File? {
        val segments = uri.pathSegments
        if (segments.size != 1) return null
        val name = segments[0]
        if (name.isEmpty() || name.contains('/') || name == ".." || name.startsWith(".tmp-")) return null
        val dir = ExportFiles.exportDir(context!!)
        val canonicalDir = dir.canonicalFile
        val file = File(dir, name)
        if (!file.isFile) return null
        val canonicalFile = file.canonicalFile
        if (!canonicalFile.path.startsWith(canonicalDir.path + File.separator)) return null
        return canonicalFile
    }

    private fun mimeFor(name: String): String = when {
        name.endsWith(".har", ignoreCase = true) -> "application/json"
        name.endsWith(".log", ignoreCase = true) -> "text/plain"
        name.endsWith(".txt", ignoreCase = true) -> "text/plain"
        else -> "application/octet-stream"
    }

    companion object {
        const val AUTHORITY_SUFFIX = ".chuckest.export.provider"
        private val DEFAULT_PROJECTION = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    }
}
