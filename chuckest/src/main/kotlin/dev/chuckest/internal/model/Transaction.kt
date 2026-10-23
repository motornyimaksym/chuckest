package dev.chuckest.internal.model

/**
 * Immutable transaction metadata persisted by the inspector (F025).
 *
 * The model mirrors the pinned upstream field surface, minus Room/Gson:
 * header lists are serialized with [dev.chuckest.internal.support.HeadersJson]
 * (order and duplicates preserved), raw payload bytes are referenced by
 * [requestRawPath]/[responseRawPath] relative to the private payload
 * directory, and decoded display text is bounded by the capture budget.
 *
 * `id == 0` means the row has not been inserted yet. `requestRawPath`/
 * [responseRawPath] are null when no raw capture exists (one-shot/duplex
 * bodies, `maxContentLength == 0`, unsupported encoding).
 */
internal data class Transaction(
    val id: Long = 0L,
    val requestDate: Long? = null,
    val responseDate: Long? = null,
    val tookMs: Long? = null,
    val protocol: String? = null,
    val method: String? = null,
    val url: String? = null,
    val hostIp: String? = null,
    val host: String? = null,
    val path: String? = null,
    val scheme: String? = null,
    val responseTlsVersion: String? = null,
    val responseCipherSuite: String? = null,
    val requestPayloadSize: Long? = null,
    val requestContentType: String? = null,
    val requestHeaders: List<Pair<String, String>>? = null,
    val requestHeadersSize: Long? = null,
    val requestBody: String? = null,
    val isRequestBodyEncoded: Boolean = false,
    val requestRawPath: String? = null,
    val responseCode: Int? = null,
    val responseMessage: String? = null,
    val error: String? = null,
    val responsePayloadSize: Long? = null,
    val responseContentType: String? = null,
    val responseHeaders: List<Pair<String, String>>? = null,
    val responseHeadersSize: Long? = null,
    val responseBody: String? = null,
    val isResponseBodyEncoded: Boolean = false,
    val responseRawPath: String? = null,
    val responseImageData: ByteArray? = null,
    val graphQlDetected: Boolean = false,
    val graphQlOperationName: String? = null,
) {
    /**
     * Network lifecycle state, derived the same way as the pinned upstream:
     * an error means the transport failed; a missing response code means the
     * request has not completed. A partial record left by a crash therefore
     * reads as [Status.Requested], never as completed (F031).
     */
    enum class Status {
        Requested,
        Complete,
        Failed,
    }

    val status: Status
        get() = when {
            error != null -> Status.Failed
            responseCode == null -> Status.Requested
            else -> Status.Complete
        }

    val isSsl: Boolean
        get() = scheme.equals("https", ignoreCase = true)

    // value-class identity for arrays in equals/hashCode
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Transaction) return false
        return id == other.id &&
            requestDate == other.requestDate &&
            responseDate == other.responseDate &&
            tookMs == other.tookMs &&
            protocol == other.protocol &&
            method == other.method &&
            url == other.url &&
            hostIp == other.hostIp &&
            host == other.host &&
            path == other.path &&
            scheme == other.scheme &&
            responseTlsVersion == other.responseTlsVersion &&
            responseCipherSuite == other.responseCipherSuite &&
            requestPayloadSize == other.requestPayloadSize &&
            requestContentType == other.requestContentType &&
            requestHeaders == other.requestHeaders &&
            requestHeadersSize == other.requestHeadersSize &&
            requestBody == other.requestBody &&
            isRequestBodyEncoded == other.isRequestBodyEncoded &&
            requestRawPath == other.requestRawPath &&
            responseCode == other.responseCode &&
            responseMessage == other.responseMessage &&
            error == other.error &&
            responsePayloadSize == other.responsePayloadSize &&
            responseContentType == other.responseContentType &&
            responseHeaders == other.responseHeaders &&
            responseHeadersSize == other.responseHeadersSize &&
            responseBody == other.responseBody &&
            isResponseBodyEncoded == other.isResponseBodyEncoded &&
            responseRawPath == other.responseRawPath &&
            (responseImageData?.let { img ->
                other.responseImageData != null && img.contentEquals(other.responseImageData)
            } ?: (other.responseImageData == null)) &&
            graphQlDetected == other.graphQlDetected &&
            graphQlOperationName == other.graphQlOperationName
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + (requestDate?.hashCode() ?: 0)
        result = 31 * result + (responseDate?.hashCode() ?: 0)
        result = 31 * result + (tookMs?.hashCode() ?: 0)
        result = 31 * result + (protocol?.hashCode() ?: 0)
        result = 31 * result + (method?.hashCode() ?: 0)
        result = 31 * result + (url?.hashCode() ?: 0)
        result = 31 * result + (hostIp?.hashCode() ?: 0)
        result = 31 * result + (host?.hashCode() ?: 0)
        result = 31 * result + (path?.hashCode() ?: 0)
        result = 31 * result + (scheme?.hashCode() ?: 0)
        result = 31 * result + (responseTlsVersion?.hashCode() ?: 0)
        result = 31 * result + (responseCipherSuite?.hashCode() ?: 0)
        result = 31 * result + (requestPayloadSize?.hashCode() ?: 0)
        result = 31 * result + (requestContentType?.hashCode() ?: 0)
        result = 31 * result + (requestHeaders?.hashCode() ?: 0)
        result = 31 * result + (requestHeadersSize?.hashCode() ?: 0)
        result = 31 * result + (requestBody?.hashCode() ?: 0)
        result = 31 * result + isRequestBodyEncoded.hashCode()
        result = 31 * result + (requestRawPath?.hashCode() ?: 0)
        result = 31 * result + (responseCode?.hashCode() ?: 0)
        result = 31 * result + (responseMessage?.hashCode() ?: 0)
        result = 31 * result + (error?.hashCode() ?: 0)
        result = 31 * result + (responsePayloadSize?.hashCode() ?: 0)
        result = 31 * result + (responseContentType?.hashCode() ?: 0)
        result = 31 * result + (responseHeaders?.hashCode() ?: 0)
        result = 31 * result + (responseHeadersSize?.hashCode() ?: 0)
        result = 31 * result + (responseBody?.hashCode() ?: 0)
        result = 31 * result + isResponseBodyEncoded.hashCode()
        result = 31 * result + (responseRawPath?.hashCode() ?: 0)
        result = 31 * result + (responseImageData?.contentHashCode() ?: 0)
        result = 31 * result + graphQlDetected.hashCode()
        result = 31 * result + (graphQlOperationName?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "Transaction(id=$id, method=$method, path=$path, status=$status)"
}

/**
 * Lightweight list projection used by the live transaction list.
 *
 * Mirrors the upstream "tuple" query: the row id and the small ordering/
 * summary columns only, so the list never loads body columns into the
 * CursorWindow (ARCHITECTURE: «Великі bytes не завантажуються до live-list
 * projection»).
 */
internal data class TransactionTuple(
    val id: Long,
    val requestDate: Long?,
    val tookMs: Long?,
    val protocol: String?,
    val method: String?,
    val host: String?,
    val path: String?,
    val scheme: String?,
    val responseCode: Int?,
    val requestPayloadSize: Long?,
    val responsePayloadSize: Long?,
    val error: String?,
    val graphQlDetected: Boolean,
    val graphQlOperationName: String?,
)
