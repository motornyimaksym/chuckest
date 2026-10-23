package dev.chuckest.internal.capture

import dev.chuckest.api.ChuckestCollector
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.support.contentType
import dev.chuckest.internal.support.graphQlOperationName
import dev.chuckest.internal.support.isGraphQlHostOrPath
import dev.chuckest.internal.support.redact
import dev.chuckest.internal.support.toDisplayPath
import dev.chuckest.internal.support.toDisplayUrl
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Records HTTP, TLS and GraphQL metadata from an OkHttp [Request]/[Response]
 * into [Transaction] rows and dispatches the lifecycle events to the
 * [ChuckestCollector] (: F002–F006, F020).
 *
 * This recorder deliberately does NOT touch request/response body bytes —
 * body capture is handled by the request and response capture pipeline. As a result it
 * is safe for body-less responses (HEAD/1xx/204/304) and never forces a body
 * read just to fill metadata.
 *
 * Capture failures are contained: every dispatch to the collector is wrapped
 * so that a storage failure never turns into a network failure for the host
 * caller (F002, F012 invariant). Such failures are counted in
 * [captureFailureCount].
 *
 * Header redaction is applied only to the persisted/logged copy — the
 * underlying OkHttp [Request]/[Response] objects are never mutated, so the
 * actual network transfer is unchanged.
 */
internal class MetadataRecorder(
    private val collector: ChuckestCollector,
    private val redactionNames: () -> Set<String>,
) {
    private val events = AtomicLong(0)
    private val failures = AtomicLong(0)
    @Volatile private var lastBuilt: Transaction? = null

    /** Total request/response/error events observed (useful telemetry + tests). */
    val eventCount: Long get() = events.get()

    /** Count of capture events whose dispatch to storage failed and was swallowed. */
    val captureFailureCount: Long get() = failures.get()

    /** Last built transaction (request, terminal response or error) — test/telemetry hook. */
    internal val lastBuiltTransaction: Transaction? get() = lastBuilt

    /**
     * Request phase (F003, F020): builds the request-side [Transaction] and
     * dispatches it through [ChuckestCollector.onRequestSent], which assigns
     * the logical id. Returns the built transaction **with the assigned id
     * populated**, so the response/error phases continue the same persisted
     * record (the id is returned synchronously by the dispatcher, before the
     * storage insert is queued).
     */
    fun recordRequest(request: Request): Transaction {
        events.incrementAndGet()
        val transaction = buildRequestTransaction(request)
        val id = try {
            collector.onRequestSent(transaction)
        } catch (t: Throwable) {
            failures.incrementAndGet()
            0L
        }
        val withId = transaction.copy(id = id)
        lastBuilt = withId
        return withId
    }

    /**
     * Request-body capture phase (F007/F008/F024): called after the body
     * has been written to the network. Persists the bounded raw capture plus
     * the decoded display text for the assigned id, and returns the updated
     * in-memory transaction so the response phase can carry the body forward.
     */
    fun recordRequestBody(previous: Transaction, result: RequestCapture.Result): Transaction {
        events.incrementAndGet()
        val id = previous.id
        val base = previous
        // The in-memory hook always reflects the captured body so tests and
        // telemetry can inspect it, even when the storage id is 0 (storage
        // dispatch unavailable, e.g. under JVM stubs).
        val updated = base.copy(
            id = if (id != 0L) id else base.id,
            requestBody = result.bodyText,
            isRequestBodyEncoded = result.isEncoded,
        )
        lastBuilt = updated
        // Only dispatch when a logical id was actually assigned; otherwise
        // there is no persisted row to update (parity with dropped events).
        if (id != 0L) {
            dispatch {
                collector.onRequestBodyCaptured(id, result.bodyText, result.isEncoded, result.rawBytes)
            }
        }
        return updated
    }

    /**
     * Terminal response phase (F003, F004, F005, F006): applies the
     * response-side metadata and dispatches [ChuckestCollector.onResponseReceived].
     *
     * @param response the response observed by the interceptor.
     * @param hostIp peer address taken from the live [okhttp3.Connection]
     * route (F005); `null` for application interceptors / cache hits — never
     * substituted by a DNS lookup.
     */
    fun recordResponse(response: Response, hostIp: String?, transaction: Transaction) {
        events.incrementAndGet()
        val updated = buildResponseTransaction(response, hostIp, transaction)
        lastBuilt = updated
        dispatch { collector.onResponseReceived(updated) }
    }

    /**
     * Terminal response phase with captured body (F009–F012, F024).
     *
     * Called from the response tee's finalization callback (EOF/close/error)
     * exactly once per transaction (F009). Applies response metadata plus the
     * bounded captured body, and dispatches the terminal collector event with
     * the bounded raw bytes so the storage layer can persist the response
     * payload asset (F010: observed bytes are stored as
     * [Transaction.responsePayloadSize]; the raw preview is stored separately).
     */
    fun recordResponseBody(
        response: Response,
        hostIp: String?,
        previous: Transaction,
        result: ResponseCapture.Result,
    ) {
        events.incrementAndGet()
        val imageBytes = result.imageBytes
        val updated = buildResponseTransaction(response, hostIp, previous).copy(
            responseBody = if (imageBytes != null) null else result.bodyText,
            isResponseBodyEncoded = if (imageBytes != null) false else result.isEncoded,
            responseImageData = imageBytes,
            responsePayloadSize = result.observedBytes,
        )
        lastBuilt = updated
        dispatch { collector.onResponseReceived(updated, result.rawBytes) }
    }

    /**
     * Terminal error phase (F002): records the transport exception as the
     * transaction error and dispatches the terminal event, so a failed request
     * is never left hanging in the `Requested` state.
     */
    fun recordError(error: IOException, transaction: Transaction) {
        events.incrementAndGet()
        val updated = transaction.copy(error = error.toString())
        lastBuilt = updated
        dispatch { collector.onResponseReceived(updated) }
    }

    private fun dispatch(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            // A capture/storage failure must never propagate to the network caller.
            failures.incrementAndGet()
        }
    }

    /** Pure request-side metadata extraction (F003, F020); no I/O, no dispatch. */
    internal fun buildRequestTransaction(request: Request): Transaction {
        val url = request.url
        // Parity with upstream RequestProcessor.processMetadata: redaction is
        // applied first, then the persisted headers AND the GraphQL operation
        // name are derived from the SAME redacted list.
        val redacted = request.headers.redact(redactionNames())
        val operationName = redacted.graphQlOperationName()
        return Transaction(
            requestDate = System.currentTimeMillis(),
            method = request.method,
            url = url.toDisplayUrl(),
            host = url.host,
            path = url.toDisplayPath(),
            scheme = url.scheme,
            requestContentType = request.body?.contentType()?.toString(),
            requestPayloadSize = request.body?.contentLength(),
            requestHeaders = redacted,
            requestHeadersSize = request.headers.byteCount(),
            graphQlDetected = operationName != null || url.isGraphQlHostOrPath(),
            graphQlOperationName = operationName,
        )
    }

    /**
     * Pure response-side metadata extraction (F003, F004, F005, F006). Mirrors
     * the pinned `ResponseProcessor.processResponseMetadata`: re-reads the
     * request-side headers from the FINAL request object (headers added later
     * in the chain are captured), then fills the response fields. No I/O.
     */
    internal fun buildResponseTransaction(
        response: Response,
        hostIp: String?,
        previous: Transaction,
    ): Transaction {
        val responseDate =
            if (response.receivedResponseAtMillis > 0) {
                response.receivedResponseAtMillis
            } else {
                System.currentTimeMillis()
            }
        val handshake = response.handshake
        return previous.copy(
            requestHeaders = response.request.headers.redact(redactionNames()),
            requestHeadersSize = response.request.headers.byteCount(),
            requestDate = if (response.sentRequestAtMillis > 0) response.sentRequestAtMillis else previous.requestDate,
            responseDate = responseDate,
            tookMs = computeTookMs(previous.requestDate, response, responseDate),
            protocol = response.protocol.toString(),
            responseCode = response.code,
            responseMessage = response.message,
            responseTlsVersion = handshake?.tlsVersion?.javaName,
            responseCipherSuite = handshake?.cipherSuite?.javaName,
            responseContentType = response.contentType,
            responseHeaders = response.headers.redact(redactionNames()),
            responseHeadersSize = response.headers.byteCount(),
            hostIp = hostIp,
        )
    }

    /**
     * Duration rules (F004), mirroring the pinned ResponseProcessor:
     * prefer the transport-provided timestamps when both are valid; otherwise
     * fall back to the recorded request time + local response time (Cronet
     * bridge fallback). Never invent a duration.
     */
    private fun computeTookMs(requestDate: Long?, response: Response, responseDate: Long): Long? =
        when {
            response.sentRequestAtMillis > 0 && response.receivedResponseAtMillis > 0 ->
                response.receivedResponseAtMillis - response.sentRequestAtMillis
            requestDate != null ->
                responseDate - requestDate
            else -> null
        }
}
