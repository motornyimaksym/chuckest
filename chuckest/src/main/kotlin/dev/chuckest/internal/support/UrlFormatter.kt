package dev.chuckest.internal.support

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * URL display formatting for the detail screen (F037).
 *
 * The DB stores the decoded URL (see [HttpUrl.toDisplayUrl]). This helper
 * produces both the decoded and encoded display forms from the stored URL.
 * The encoded form re-encodes path segments and query via OkHttp HttpUrl.
 *
 * [doesUrlRequireEncoding] returns true only when the two forms actually
 * differ, so the toggle button is hidden for URLs without percent-escapes
 * or special characters (F037: "видимий коли форми відрізняються").
 *
 * Network URL and stored source are never rewritten — this is a pure
 * display helper (F037).
 */
internal class FormattedUrl private constructor(
    val url: String,
    val pathWithQuery: String,
) {
    companion object {
        /**
         * Returns the formatted URL for the given [url] in [encoded] or decoded form.
         * Returns null when the URL cannot be parsed.
         */
        fun from(url: String?, encoded: Boolean): FormattedUrl? {
            val httpUrl = url?.toHttpUrlOrNull() ?: return null
            return if (encoded) encodedFrom(httpUrl) else decodedFrom(httpUrl)
        }

        /**
         * Returns true when the encoded and decoded forms differ, i.e. when
         * the URL toggle should be visible (F037).
         */
        fun doesUrlRequireEncoding(url: String?): Boolean {
            val httpUrl = url?.toHttpUrlOrNull() ?: return false
            return encodedFrom(httpUrl).url != decodedFrom(httpUrl).url
        }

        private fun encodedFrom(httpUrl: HttpUrl): FormattedUrl {
            val path = httpUrl.encodedPathSegments.joinToString("/")
            val pathWithQuery = if (httpUrl.encodedQuery?.isNotBlank() == true) {
                "${if (path.isNotBlank()) "/$path" else ""}?${httpUrl.encodedQuery}"
            } else {
                if (path.isNotBlank()) "/$path" else ""
            }
            return FormattedUrl(buildUrl(httpUrl, pathWithQuery), pathWithQuery)
        }

        private fun decodedFrom(httpUrl: HttpUrl): FormattedUrl {
            val path = httpUrl.pathSegments.joinToString("/")
            val query = httpUrl.query.orEmpty()
            val pathWithQuery = if (query.isNotBlank()) {
                "${if (path.isNotBlank()) "/$path" else ""}?$query"
            } else {
                if (path.isNotBlank()) "/$path" else ""
            }
            return FormattedUrl(buildUrl(httpUrl, pathWithQuery), pathWithQuery)
        }

        private fun buildUrl(httpUrl: HttpUrl, pathWithQuery: String): String {
            val showPort = !((httpUrl.scheme == "https" && httpUrl.port == 443) ||
                    (httpUrl.scheme == "http" && httpUrl.port == 80))
            return if (showPort) {
                "${httpUrl.scheme}://${httpUrl.host}:${httpUrl.port}$pathWithQuery"
            } else {
                "${httpUrl.scheme}://${httpUrl.host}$pathWithQuery"
            }
        }
    }
}
