package dev.chuckest.sample

import android.content.Context
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.brotli.BrotliDecoder

/**
 * Compile-time wiring fixture for the FULL (brotli) debug profile (F015).
 *
 * Lives in the `brotliDebug` source set, so it is compiled only into the
 * `sample` `brotliDebug` variant — the only profile where the optional
 * `chuckest-brotli` module is on the classpath. It pins the explicit
 * registration contract: the plugin is enabled by calling
 * [ChuckestInterceptor.Builder.addContentEncodingDecoder] with
 * [BrotliDecoder]; there is no ContentProvider initializer, reflection or
 * ServiceLoader auto-discovery, and merely linking the module never switches
 * decoding on. Not executed at runtime.
 */
object DecoderRegistration {

    fun buildFullProfileInterceptor(context: Context, collector: ChuckestCollector): ChuckestInterceptor =
        ChuckestInterceptor.Builder(context)
            .collector(collector)
            .addContentEncodingDecoder(BrotliDecoder())
            .build()

    fun exercise(context: Context) {
        val interceptor = buildFullProfileInterceptor(context, ChuckestCollector(context))
        val sink: List<Any?> = listOf(interceptor)
    }
}
