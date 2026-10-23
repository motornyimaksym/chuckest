package dev.chuckest.internal.export

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Export file management (F055/F056): writing exports atomically in the
 * app-private cache directory, generating unique names and recycling stale
 * export files so the cache stays bounded.
 */
internal object ExportFiles {

    const val EXPORT_DIR_NAME = "chuckest_exports"

    private val uniqueId = AtomicLong()

    fun exportDir(context: Context): File =
        File(context.cacheDir, EXPORT_DIR_NAME).apply { mkdirs() }

    /**
     * Atomically writes [content] to a new uniquely-named export file in the
     * export cache; `temp` + `rename` guarantees readers never observe a
     * partial file. Stale export files older than 1 hour are pruned on write.
     *
     * @return the created file, or null on I/O failure.
     */
    fun writeExport(context: Context, content: String, baseName: String, extension: String = "txt"): File? {
        val dir = exportDir(context)
        pruneStale(dir)
        val file = File(dir, "$baseName-${System.currentTimeMillis()}-${uniqueId.getAndIncrement()}.$extension")
        val temp = File(dir, ".tmp-${file.name}")
        return try {
            temp.writeText(content)
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
            file
        } catch (t: Throwable) {
            temp.delete()
            file.delete()
            null
        }
    }

    /** Removes export files older than 1 hour (bounded cache). */
    fun pruneStale(dir: File) {
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        dir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) f.delete()
        }
    }
}
