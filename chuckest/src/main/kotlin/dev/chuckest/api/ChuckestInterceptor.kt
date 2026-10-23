package dev.chuckest.api

import android.content.Context
import dev.chuckest.internal.capture.MetadataRecorder
import dev.chuckest.internal.capture.RequestCapture
import dev.chuckest.internal.capture.ResponseCapture
import dev.chuckest.internal.support.ChuckestInterceptorConfig
import dev.chuckest.internal.support.SkipRules
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * OkHttp interceptor that captures HTTP(S) transactions for the Chuckest
 * inspector.
 *
 * The interceptor can be added as an application or network interceptor; the
 * observable metadata differs by position in the OkHttp chain (peer address is
 * only available from the network side, cache hits and redirects appear
 * differently). Skip evaluation runs before any capture work; skipped
 * requests leave no capture artifacts.
 *
 * Request/response metadata (URL, headers, status, protocol, TLS,
 * GraphQL) is recorded via [MetadataRecorder]. Bounded, non-invasive
 * body capture for requests and responses ([RequestCapture]/[ResponseCapture])
 * — the caller always receives the original response or the original
 * [IOException] is re-thrown, and capture failures never become network
 * failures (F012).
 *
 * @see ChuckestCollector
 * @see BodyDecoder
 * @see ContentEncodingDecoder
 */
public class ChuckestInterceptor private constructor(builder: Builder, context: Context) : Interceptor {

    internal val config: ChuckestInterceptorConfig = builder.buildConfig()

    private val runtimeRedactionNames: MutableSet<String> = config.redactionNames.toMutableSet()

    private val collector: ChuckestCollector =
        config.collector ?: ChuckestCollector(context)

    private val recorder = MetadataRecorder(collector) { effectiveRedactionNames }

    /** Test/telemetry hook: the metadata recorder backing this interceptor. */
    internal val metadataRecorder: MetadataRecorder get() = recorder

    @Throws(IOException::class)
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val shouldProcess = !SkipRules.shouldSkip(
            url.encodedPath,
            url.host,
            config.skipPaths,
            config.skipPathRegexes,
            config.skipDomains,
            config.skipDomainRegexes,
        )

        if (shouldProcess) {
            val transaction = recorder.recordRequest(request)
            val id = transaction.id
            // Bounded, non-invasive body capture (F007/F008/F024): the body is
            // tee'd during the single real network write; one-shot/duplex
            // bodies and maxContentLength == 0 return null (no wrap, no body).
            val capture = RequestCapture.start(
                request,
                config.maxContentLength,
                config.bodyDecoders,
                config.contentEncodingDecoders,
            )
            val wrappedRequest = capture?.request ?: request
            return try {
                val response = chain.proceed(wrappedRequest)
                // Peer IP only from the live route (F005); null for
                // application-mode / cache hits — no DNS substitution.
                val hostIp = chain.connection()
                    ?.route()
                    ?.socketAddress
                    ?.address
                    ?.hostAddress
                // Body is recorded only on a completed write; a transport
                // failure leaves the body absent (F008/F012).
                val txWithBody = capture?.let { recorder.recordRequestBody(transaction, it.finish()) } ?: transaction
                // bounded response-body tee (F009/F010/F011/F012/F024).
                // The terminal collector event is dispatched from the tee's
                // finalization callback (EOF/close/error) exactly once.
                val responseCapture = ResponseCapture.start(
                    response,
                    config.maxContentLength,
                    config.alwaysReadResponseBody,
                    config.bodyDecoders,
                    config.contentEncodingDecoders,
                ) { cap, _ ->
                    recorder.recordResponseBody(response, hostIp, txWithBody, cap.result())
                }
                val finalResponse = responseCapture?.response ?: response
                if (responseCapture == null) {
                    // No body to capture (HEAD/1xx/204/304, empty body, or
                    // zero budget): dispatch the terminal event immediately,
                    // preserving the original response.
                    recorder.recordResponse(finalResponse, hostIp, txWithBody)
                }
                finalResponse
            } catch (e: IOException) {
                // Preserve the original network error for the caller; the body
                // write did not complete, so no request body is recorded.
                recorder.recordError(e, transaction)
                throw e
            }
        }

        return chain.proceed(request)
    }

    /**
     * Adds [headerName]s to the redaction set at runtime (instance level).
     *
     * Matching is case-insensitive; the stored value is replaced with `**` in
     * persisted/observed metadata only. Network headers are never mutated.
     * Automatic body/query redaction is not promised.
     */
    public fun redactHeader(vararg headerName: String) {
        runtimeRedactionNames.addAll(headerName)
    }

    /** Effective redaction names: builder configuration plus runtime additions. */
    internal val effectiveRedactionNames: Set<String>
        get() = config.redactionNames + runtimeRedactionNames

    public class Builder(private val context: Context) {
        private var collector: ChuckestCollector? = null
        private var maxContentLength: Long = DEFAULT_MAX_CONTENT_LENGTH
        private var alwaysReadResponseBody: Boolean = false
        private var createShortcut: Boolean = true
        private val headersToRedact: MutableSet<String> = mutableSetOf()
        private val bodyDecoders: MutableList<BodyDecoder> = mutableListOf()
        private val contentEncodingDecoders: MutableList<ContentEncodingDecoder> = mutableListOf()
        private val skipPaths: MutableSet<String> = mutableSetOf()
        private val skipPathsRegex: MutableSet<Regex> = mutableSetOf()
        private val skipDomains: MutableSet<String> = mutableSetOf()
        private val skipDomainsRegex: MutableSet<Regex> = mutableSetOf()

        /** Uses [collector] for storage/notification instead of creating a default one. */
        public fun collector(collector: ChuckestCollector): Builder =
            apply { this.collector = collector }

        /**
         * Maximum number of body bytes captured per request/response.
         *
         * `0` disables body capture (metadata only). Negative values are
         * invalid and fail fast; capture continues to be bounded, and the
         * caller transfer is never blocked after the limit is reached (F010,
         * F024).
         */
        public fun maxContentLength(length: Long): Builder =
            apply {
                require(length >= 0) { "maxContentLength must be >= 0, was: $length" }
                this.maxContentLength = length
            }

        /** Adds header names to redact before persistence/export (case-insensitive). */
        public fun redactHeaders(headerNames: Iterable<String>): Builder =
            apply { headersToRedact.addAll(headerNames) }

        /** Adds header names to redact before persistence/export (case-insensitive). */
        public fun redactHeaders(vararg headerNames: String): Builder =
            apply { headersToRedact.addAll(headerNames) }

        /**
         * Opt-in bounded draining of finite response bodies on close.
         *
         * Disabled by default. When enabled, the inspector reads the rest of a
         * finite response after the caller finishes or the body is closed;
         * infinite streams, cancellation and budget exhaustion stop the drain
         * and mark the capture incomplete (F011, F024).
         */
        public fun alwaysReadResponseBody(enable: Boolean): Builder =
            apply { this.alwaysReadResponseBody = enable }

        /**
         * Registers a custom display decoder.
         *
         * Decoders run in registration order before the built-in text decoder;
         * the first non-null result wins, [java.io.IOException] falls through
         * to the next decoder. Input is an immutable bounded captured body.
         */
        public fun addBodyDecoder(decoder: BodyDecoder): Builder =
            apply { bodyDecoders.add(decoder) }

        /**
         * Registers a content-encoding decompressor for one `Content-Encoding`
         * value. Registration is explicit; there is no auto-discovery and the
         * core has no dependency on any concrete decoder.
         */
        public fun addContentEncodingDecoder(decoder: ContentEncodingDecoder): Builder =
            apply { contentEncodingDecoders.add(decoder) }

        /**
         * Skips requests whose encoded path exactly matches one of [paths].
         *
         * String paths are normalized the same way the request URL is:
         * blank/empty segments collapse, so `""` and `"///"` both normalize to
         * `"/"` (F018).
         */
        public fun skipPaths(vararg paths: String): Builder =
            apply {
                paths.forEach { skipPaths.add(SkipRules.normalizePath(it)) }
            }

        /** Skips requests whose encoded path fully matches [path]. */
        public fun skipPaths(path: Regex): Builder =
            apply { skipPathsRegex.add(path) }

        /**
         * Skips requests whose host exactly matches one of [domains].
         *
         * Domains are lower-cased before comparison; subdomains are not
         * skipped by a parent-domain entry (F019).
         */
        public fun skipDomains(vararg domains: String): Builder =
            apply { skipDomains.addAll(domains.map { it.lowercase() }) }

        /** Skips requests whose host fully matches [domain]. */
        public fun skipDomains(domain: Regex): Builder =
            apply { skipDomainsRegex.add(domain) }

        /** Controls creation of the dynamic app shortcut (API 25+). */
        public fun createShortcut(enable: Boolean): Builder =
            apply { this.createShortcut = enable }

        public fun build(): ChuckestInterceptor {
            if (createShortcut) {
                // F060: dynamic inspector shortcut, once per process; failures
                // are contained and never affect capture.
                dev.chuckest.internal.notification.ShortcutController.ensureRegistered(context)
            }
            return ChuckestInterceptor(this, context)
        }

        internal fun buildConfig(): ChuckestInterceptorConfig =
            ChuckestInterceptorConfig(
                maxContentLength = maxContentLength,
                alwaysReadResponseBody = alwaysReadResponseBody,
                createShortcut = createShortcut,
                collector = collector,
                redactionNames = headersToRedact.toSet(),
                bodyDecoders = bodyDecoders.toList(),
                contentEncodingDecoders = contentEncodingDecoders.toList(),
                skipPaths = skipPaths,
                skipPathRegexes = skipPathsRegex,
                skipDomains = skipDomains,
                skipDomainRegexes = skipDomainsRegex,
            )
    }

    /** Convenience constructor with all documented defaults. */
    public constructor(context: Context) : this(Builder(context), context)

    public companion object {
        /** Documented safe default: 250 000 captured bytes per body. */
        public const val DEFAULT_MAX_CONTENT_LENGTH: Long = 250_000L
    }
}
