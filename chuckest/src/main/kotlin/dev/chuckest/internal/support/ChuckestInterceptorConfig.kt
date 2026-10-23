package dev.chuckest.internal.support

import dev.chuckest.api.BodyDecoder
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ContentEncodingDecoder

/**
 * Immutable snapshot of [dev.chuckest.api.ChuckestInterceptor.Builder]
 * configuration held by the interceptor.
 *
 * Internal: not part of the public API surface and excluded from the
 * full/no-op parity comparison.
 */
internal class ChuckestInterceptorConfig(
    internal val maxContentLength: Long,
    internal val alwaysReadResponseBody: Boolean,
    internal val createShortcut: Boolean,
    internal val collector: ChuckestCollector?,
    internal val redactionNames: Set<String>,
    internal val bodyDecoders: List<BodyDecoder>,
    internal val contentEncodingDecoders: List<ContentEncodingDecoder>,
    internal val skipPaths: Set<String>,
    internal val skipPathRegexes: Set<Regex>,
    internal val skipDomains: Set<String>,
    internal val skipDomainRegexes: Set<Regex>,
)
