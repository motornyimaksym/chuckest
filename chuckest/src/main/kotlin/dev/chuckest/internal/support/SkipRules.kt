package dev.chuckest.internal.support

/**
 * Fixed skip-path/skip-domain contract (F018, F019).
 *
 * Path semantics:
 * - configured string paths are normalized exactly like the request's
 * encoded path: blank/empty segments collapse, so `""` and `"///"` both
 * become `"/"`;
 * - exact string match or full [Regex.matches] match on the encoded path;
 * - a path hit short-circuits domain evaluation (upstream behavior).
 *
 * Domain semantics:
 * - configured string domains are lower-cased; matching is against the
 * request host; subdomains are not skipped by a parent-domain entry;
 * - domain regexes use full match on the host.
 */
internal object SkipRules {
    /**
     * Normalizes a configured path by collapsing empty segments, mirroring
     * how path comparison is documented (F018): `""` and `"///"` both
     * normalize to `"/"`, `"a//b"` to `"/a/b"`, `"x/"` to `"/x"`.
     *
     * Note: OkHttp's HttpUrl parsing preserves empty segments (e.g.
     * `///`), so the request's `encodedPath` is compared verbatim against
     * configured regexes; only configured string paths go through this
     * normalization before comparison.
     */
    internal fun normalizePath(path: String): String {
        val segments = path.split('/').filter { it.isNotEmpty() }
        return if (segments.isEmpty()) "/" else segments.joinToString("/", prefix = "/")
    }

    internal fun shouldSkip(
        encodedPath: String,
        host: String,
        skipPaths: Set<String>,
        skipPathRegexes: Set<Regex>,
        skipDomains: Set<String>,
        skipDomainRegexes: Set<Regex>,
    ): Boolean {
        if (skipPaths.contains(encodedPath) || skipPathRegexes.any { it.matches(encodedPath) }) {
            return true
        }
        // F019: domains are evaluated in lowercase format, so the host is
        // lower-cased before exact/regex comparison (OkHttp already returns a
        // lower-cased host; this keeps the contract robust for any caller).
        val lowerHost = host.lowercase()
        return skipDomains.contains(lowerHost) || skipDomainRegexes.any { it.matches(lowerHost) }
    }
}
