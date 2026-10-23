package dev.consumer.noop

import android.content.Context
import dev.chuckest.api.Chuckest
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.ExportFormat
import okhttp3.OkHttpClient

/**
 * NOOP-profile consumer usage (published artifact only): the identical public
 * facade compiled from the same call sites as the FULL profile. The release
 * integration must compile and run without the real inspector's storage/UI/
 * notification/decoder classes on the classpath.
 */
object NoopUsage {

    fun client(context: Context): OkHttpClient {
        val collector = ChuckestCollector(context)
        val interceptor = ChuckestInterceptor.Builder(context)
            .collector(collector)
            .build()
        return OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
    }

    fun isInspectorActive(): Boolean = Chuckest.isOp

    fun logFormat(): ExportFormat = ExportFormat.LOG
}
