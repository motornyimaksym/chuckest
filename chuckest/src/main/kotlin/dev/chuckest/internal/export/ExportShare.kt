package dev.chuckest.internal.export

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File

/**
 * Share helpers for export content (F055). No AndroidX FileProvider/
 * ShareCompat: our own [ExportProvider] serves read-only content URIs, and
 * sharing uses plain ACTION_SEND with read grants.
 */
internal object ExportShare {

    /** Shares [text] as text/plain via the system chooser. */
    fun shareAsText(context: Context, title: String, subject: String, text: String): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        return Intent.createChooser(send, title)
    }

    /**
     * Shares [file] (already written by [ExportFiles]) through [ExportProvider].
     * Grants read access to the target via ClipData + FLAG_GRANT_READ_URI_PERMISSION.
     */
    fun shareAsFile(context: Context, file: File, title: String, subject: String, clipLabel: String): Intent? {
        val uri = uriFor(context, file) ?: return null
        val type = context.contentResolver.getType(uri) ?: "application/octet-stream"
        val send = Intent(Intent.ACTION_SEND).apply {
            this.type = type
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(clipLabel, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, title)
    }

    fun uriFor(context: Context, file: File): Uri? {
        val dir = ExportFiles.exportDir(context).canonicalFile
        val canonical = file.canonicalFile
        if (!canonical.path.startsWith(dir.path + java.io.File.separator)) return null
        return Uri.parse("content://${context.packageName}${ExportProvider.AUTHORITY_SUFFIX}/${canonical.name}")
    }
}
