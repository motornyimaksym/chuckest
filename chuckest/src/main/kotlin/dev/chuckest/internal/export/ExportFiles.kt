package dev.chuckest.internal.export

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

/** Atomic, size-bounded exports in the app-private cache. */
internal object ExportFiles {
    const val EXPORT_DIR_NAME = "chuckest_exports"
    const val MAX_EXPORT_BYTES = 8L * 1024 * 1024
    const val MAX_CACHE_BYTES = 32L * 1024 * 1024
    const val MAX_CACHE_FILES = 8
    private val uniqueId = AtomicLong()

    fun exportDir(context: Context): File = File(context.cacheDir, EXPORT_DIR_NAME).apply {
        check(isDirectory || mkdirs()) { "Cannot create export cache" }
    }

    fun writeExport(context: Context, content: String, baseName: String, extension: String = "txt"): File? =
        writeStream(context, baseName, extension) { output ->
            val writer = output.writer(Charsets.UTF_8)
            writer.write(content)
            writer.flush()
        }

    @Synchronized
    fun writeStream(context: Context, baseName: String, extension: String, write: (OutputStream) -> Unit): File? {
        require(baseName.matches(Regex("[A-Za-z0-9_-]+")) && extension.matches(Regex("[A-Za-z0-9]+")))
        var temp: File? = null
        var result: File? = null
        return try {
            val dir = exportDir(context)
            pruneStale(dir)
            // Reserve enough space for the largest possible new export.
            val files = dir.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith(".tmp-") }.sortedBy { it.lastModified() }.toMutableList()
            var bytes = files.sumOf { it.length() }
            while (files.isNotEmpty() && (files.size >= MAX_CACHE_FILES || bytes > MAX_CACHE_BYTES - MAX_EXPORT_BYTES)) {
                val oldest = files.removeAt(0)
                val size = oldest.length()
                if (!oldest.delete()) throw IOException("Cannot enforce export cache budget")
                bytes -= size
            }
            result = File(dir, "$baseName-${System.currentTimeMillis()}-${uniqueId.getAndIncrement()}.$extension")
            temp = File(dir, ".tmp-${result.name}")
            temp.outputStream().buffered().use { stream -> write(BudgetOutputStream(stream, MAX_EXPORT_BYTES)) }
            if (!temp.renameTo(result)) throw IOException("Cannot commit export")
            result
        } catch (_: Exception) {
            temp?.delete()
            result?.delete()
            null
        }
    }

    fun pruneStale(dir: File) {
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        dir.listFiles().orEmpty().forEach {
            if (it.isFile && (it.name.startsWith(".tmp-") || it.lastModified() < cutoff)) it.delete()
        }
    }

    private class BudgetOutputStream(private val delegate: OutputStream, private val budget: Long) : OutputStream() {
        private var written = 0L
        override fun write(value: Int) { reserve(1); delegate.write(value) }
        override fun write(bytes: ByteArray, offset: Int, count: Int) { reserve(count); delegate.write(bytes, offset, count) }
        override fun flush() = delegate.flush()
        private fun reserve(count: Int) {
            if (count > budget - written) throw IOException("Export byte budget exceeded")
            written += count
        }
    }
}
