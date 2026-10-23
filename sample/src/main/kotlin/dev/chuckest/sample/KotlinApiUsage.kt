package dev.chuckest.sample

import android.content.Context
import android.net.Uri
import dev.chuckest.api.BodyDecoder
import dev.chuckest.api.Chuckest
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.ContentEncodingDecoder
import dev.chuckest.api.ExportFormat
import dev.chuckest.api.RetentionManager
import okhttp3.Request
import okhttp3.Response
import okio.ByteString
import java.io.InputStream

/**
 * Compile-time usage fixture for a Kotlin consumer (F062).
 *
 * Pins the public Chuckest API surface for Kotlin: names, overloads, default
 * arguments and nullable/error semantics. This class must compile unchanged
 * against both the full and the no-op artifact (sample debug vs release
 * variants). It is not executed at runtime.
 */
object KotlinApiUsage {

    private val identity = object : ContentEncodingDecoder {
        override val encoding: String = "identity"
        override fun decode(capturedInput: InputStream): InputStream = capturedInput
    }

    private val textDecoder = object : BodyDecoder {
        override fun decodeRequest(request: Request, body: ByteString): String? = null
        override fun decodeResponse(response: Response, body: ByteString): String? = null
    }

    fun buildInterceptor(context: Context, collector: ChuckestCollector): ChuckestInterceptor =
        ChuckestInterceptor.Builder(context)
            .collector(collector)
            .maxContentLength(ChuckestInterceptor.DEFAULT_MAX_CONTENT_LENGTH)
            .redactHeaders(listOf("X-Api-Key", "Authorization"))
            .alwaysReadResponseBody(false)
            .addBodyDecoder(textDecoder)
            .addContentEncodingDecoder(identity)
            .skipPaths("/health", "/metrics")
            .skipPaths(Regex("/assets/.*"))
            .skipDomains("example.invalid")
            .skipDomains(Regex(".*\\.internal\\.invalid"))
            .createShortcut(true)
            .build()

    fun exercise(context: Context) {
        val interceptor: ChuckestInterceptor = buildInterceptor(context, ChuckestCollector(context))
        interceptor.redactHeader("X-Trace-Id")
        val collector = ChuckestCollector(context, false, RetentionManager.Period.ONE_HOUR)
        collector.showNotification = true
        val manager = RetentionManager(context, RetentionManager.Period.FOREVER)
        val extension: String = manager.period.name + ":" + ExportFormat.HAR.extension
        val export: Uri? = collector.writeTransactions(context, null)
        val exportHar: Uri? = collector.writeTransactions(context, 0L, ExportFormat.HAR)
        val launch = Chuckest.getLaunchIntent(context)
        Chuckest.dismissNotifications(context)
        val noOp: Boolean = !Chuckest.isOp
        val sink: List<Any?> = listOf(interceptor, collector, manager, extension, export, exportHar, launch, noOp)
    }
}
