package dev.consumer.full

import android.content.Context
import dev.chuckest.api.Chuckest
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.ContentEncodingDecoder
import dev.chuckest.api.ExportFormat
import dev.chuckest.brotli.BrotliDecoder
import okhttp3.OkHttpClient

/**
 * FULL-profile consumer usage (published artifacts only): the same public API
 * exercised from Kotlin, with the Brotli decoder registered explicitly via
 * [ContentEncodingDecoder], as the release contract requires. Sources are
 * compiled against the local repository artifacts; no project substitution is
 * used.
 */
object FullUsage {

    /** Explicit registration of the optional decoder (no auto-discovery). */
    val decoder: ContentEncodingDecoder = BrotliDecoder()

    fun client(context: Context): OkHttpClient {
        val collector = ChuckestCollector(context)
        val interceptor = ChuckestInterceptor.Builder(context)
            .collector(collector)
            .addContentEncodingDecoder(decoder)
            .build()
        return OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
    }

    fun isInspectorActive(): Boolean = Chuckest.isOp

    fun logFormat(): ExportFormat = ExportFormat.LOG
}
