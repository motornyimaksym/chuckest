package dev.chuckest.internal.capture

import dev.chuckest.internal.support.SkipRules
import dev.chuckest.internal.support.redact
import okhttp3.Headers
import okhttp3.RequestBody

/**
 * Central capture policy for the Chuckest interceptor (F007–F008,
 * F017–F019, F024).
 *
 * Encapsulates the fixed contracts for:
 * - request skipping by encoded path and host (F018, F019);
 * - case-insensitive header redaction (F017);
 * - the bounded capture budget `maxContentLength` (F007, F024).
 *
 * All decisions are pure and side-effect free so they can be unit-tested
 * deterministically.
 */
internal class CapturePolicy(
    val maxContentLength: Long,
    val skipPaths: Set<String>,
    val skipPathRegexes: Set<Regex>,
    val skipDomains: Set<String>,
    val skipDomainRegexes: Set<Regex>,
    val redactionNames: Set<String>,
) {
    /**
     * Returns `true` when the request must be skipped entirely (no capture
     * artifacts created). Delegates to [SkipRules] so the matching contract
     * stays identical to the documented F018/F019 semantics.
     */
    fun shouldSkip(encodedPath: String, host: String): Boolean =
        SkipRules.shouldSkip(
            encodedPath = encodedPath,
            host = host,
            skipPaths = skipPaths,
            skipPathRegexes = skipPathRegexes,
            skipDomains = skipDomains,
            skipDomainRegexes = skipDomainRegexes,
        )

    /**
     * Case-insensitive header redaction (F017). Returns a new list of
     * (name, value) pairs in wire order with every redacted value replaced by
     * `"**"`; duplicates and order are preserved and the input [Headers] is
     * never mutated.
     */
    fun redact(headers: Headers): List<Pair<String, String>> = headers.redact(redactionNames)

    /**
     * Decides whether the [body] should be captured (F007, F008):
     * - no body or non-positive budget → `false`;
     * - one-shot or duplex bodies → `false` (F008, never consumed for
     * logging, never re-wrapped so there is no extra `writeTo`);
     * - otherwise → `true`.
     */
    fun shouldCaptureBody(body: RequestBody?): Boolean =
        body != null && maxContentLength > 0L && !body.isOneShot() && !body.isDuplex()
}
