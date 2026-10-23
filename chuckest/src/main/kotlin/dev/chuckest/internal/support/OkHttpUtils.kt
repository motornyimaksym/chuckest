package dev.chuckest.internal.support

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Response
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED
import java.net.HttpURLConnection.HTTP_NO_CONTENT
import java.net.HttpURLConnection.HTTP_OK
import java.util.Locale

private const val HTTP_CONTINUE = 100

/**
 * Response-body presence rules (F022), mirrored from the pinned upstream
 * `OkHttpUtils`:
 *
 * - a HEAD response never carries a body, regardless of headers;
 * - codes outside `1xx`/`204`/`304` always have a (possibly empty) body;
 * - for `1xx`/`204`/`304`, a present `Content-Length > 0` or a
 * `Transfer-Encoding: chunked` header wins over the code: malformed but
 * tolerated responses are read per their headers.
 */
internal fun Response.hasBody(): Boolean {
    // HEAD requests never yield a body regardless of the response headers.
    if (request.method == "HEAD") {
        return false
    }

    val responseCode = code
    if ((responseCode < HTTP_CONTINUE || responseCode >= HTTP_OK) &&
        responseCode != HTTP_NO_CONTENT &&
        responseCode != HTTP_NOT_MODIFIED
    ) {
        return true
    }

    // If the Content-Length or Transfer-Encoding headers disagree with the
    // response code, the response is malformed. For best compatibility we
    // honor the headers.
    return contentLengthHeader > 0 || isChunked
}

/** Parsed `Content-Length` header; `-1` when absent or unparseable. */
private val Response.contentLengthHeader: Long
    get() = header("Content-Length")?.toLongOrNull() ?: -1L

/** `Transfer-Encoding: chunked` (case-insensitive). */
internal val Response.isChunked: Boolean
    get() = header("Transfer-Encoding").equals("chunked", ignoreCase = true)

/**
 * `Content-Type` header as a plain string (`null` when absent). Capture keeps
 * it verbatim — it is never inferred or normalized (F003).
 */
internal val Response.contentType: String?
    get() = header("Content-Type")

/**
 * All (name, value) pairs in wire order, duplicates included (F003).
 */
internal fun Headers.toPairs(): List<Pair<String, String>> =
    (0 until size).map { index -> name(index) to value(index) }

/**
 * Case-insensitive redaction (F017): every pair whose name matches one of
 * [names] is replaced by `"**"`. Names, order and duplicates are preserved;
 * the input [Headers] is never mutated, so the network transfer is unchanged.
 */
internal fun Headers.redact(names: Set<String>): List<Pair<String, String>> {
    val redacted = mutableListOf<Pair<String, String>>()
    for (index in 0 until size) {
        val name = name(index)
        val value = value(index)
        val hit = names.any { it.equals(name, ignoreCase = true) }
        redacted += name to (if (hit) REDACTED_VALUE else value)
    }
    return redacted
}

private const val REDACTED_VALUE = "**"

/** Lower-cased header lookup (case-insensitive). */
internal fun Headers.valueCaseInsensitive(name: String): String? =
    names().firstOrNull { it.equals(name, ignoreCase = true) }?.let { this[it] }

internal fun String.lowerRoot(): String = lowercase(Locale.ROOT)

/**
 * Display URL (decoded) with default ports 80/443 hidden — mirrors the
 * pinned upstream `FormattedUrl.fromHttpUrl(url, encoded = false)` +
 * `populateUrl` logic (F003).
 */
internal fun HttpUrl.toDisplayUrl(): String {
    val path = toDisplayPath()
    val showPort = !((scheme == "https" && port == 443) || (scheme == "http" && port == 80))
    return if (showPort) "$scheme://$host:$port$path" else "$scheme://$host$path"
}

/** Decoded path with query; empty path stays empty (mirrors upstream). */
internal fun HttpUrl.toDisplayPath(): String {
    val segments = pathSegments.joinToString("/")
    val path = if (segments.isNotBlank()) "/$segments" else ""
    val query = query.orEmpty()
    return if (query.isBlank()) path else "$path?$query"
}

/** GraphQL detection by host/path segments (F020, upstream parity). */
internal fun HttpUrl.isGraphQlHostOrPath(): Boolean =
    pathSegments.contains("graphql") || host.contains("graphql")

/**
 * First header whose name contains "operation-name" (case-insensitive),
 * mirroring the pinned `setGraphQlOperationName` (F020).
 */
internal fun Headers.graphQlOperationName(): String? =
    toPairs().graphQlOperationName()

/** List overload: same lookup over an already-redacted pair list (F020 parity). */
internal fun List<Pair<String, String>>.graphQlOperationName(): String? =
    firstOrNull { it.first.lowercase().contains("operation-name") }?.second
