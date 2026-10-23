package dev.chuckest.api

import android.content.Context
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * No-op [Interceptor] for release builds.
 *
 * Always passes the request and response through unchanged, without capture,
 * storage, redaction or skip side effects. The public surface (constructors,
 * builder methods, [redactHeader]) is identical to the full
 * [dev.chuckest.api.ChuckestInterceptor] so the same consumer code compiles
 * against either artifact (F062). Validation semantics match the full
 * implementation: a negative [Builder.maxContentLength] fails fast.
 */
public class ChuckestInterceptor private constructor(builder: Builder, context: Context) : Interceptor {

    @Throws(IOException::class)
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())

    /** No-op: no redaction is applied in the release artifact. */
    public fun redactHeader(vararg headerName: String) = Unit

    public class Builder(private val context: Context) {
        /** Same validation contract as the full implementation: limit must be >= 0. */
        public fun maxContentLength(length: Long): Builder =
            apply {
                require(length >= 0) { "maxContentLength must be >= 0, was: $length" }
            }

        public fun collector(collector: ChuckestCollector): Builder = this

        public fun redactHeaders(headerNames: Iterable<String>): Builder = this

        public fun redactHeaders(vararg headerNames: String): Builder = this

        public fun alwaysReadResponseBody(enable: Boolean): Builder = this

        public fun addBodyDecoder(decoder: BodyDecoder): Builder = this

        public fun addContentEncodingDecoder(decoder: ContentEncodingDecoder): Builder = this

        public fun skipPaths(vararg paths: String): Builder = this

        public fun skipPaths(path: Regex): Builder = this

        public fun skipDomains(vararg domains: String): Builder = this

        public fun skipDomains(domain: Regex): Builder = this

        public fun createShortcut(enable: Boolean): Builder = this

        public fun build(): ChuckestInterceptor = ChuckestInterceptor(this, context)
    }

    /** Convenience constructor; identical contract to the full implementation. */
    public constructor(context: Context) : this(Builder(context), context)

    public companion object {
        /** Same documented default as the full implementation. */
        public const val DEFAULT_MAX_CONTENT_LENGTH: Long = 250_000L
    }
}
