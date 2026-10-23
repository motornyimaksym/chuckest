package dev.chuckest.internal.collection

import dev.chuckest.internal.model.Transaction

/**
 * Storage operations the collector dispatcher depends on.
 *
 * Kept as an interface so the dispatcher's ordering, id-assignment, terminal
 * transition and overflow behavior can be tested deterministically on the JVM
 * (T-F023/T-F026) with a fake implementation; production is backed by
 * `TransactionStore`.
 */
internal interface TransactionWriter {
    /** Inserts or refreshes the request-side fields for an assigned [Transaction.id]. */
    fun insertRequest(transaction: Transaction): Boolean

    /**
     * Applies the request-side captured-body fields for an assigned
     * [Transaction.id] (F007/F008). A request-side, non-terminal partial
     * update: it must run before the terminal [applyResponse] so that the
     * captured body is persisted, and it must never touch a row that already
     * reached a terminal state. [rawBytes] (the bounded raw capture, may be
     * empty) is stored as the request payload file; `bodyText`/`isEncoded`
     * carry the decoded display text.
     */
    fun applyRequestBody(
        id: Long,
        bodyText: String?,
        isEncoded: Boolean,
        rawBytes: ByteArray?,
    ): Boolean

    /**
     * Applies response/error fields as a terminal transition for an assigned
     * [Transaction.id]. [rawBytes] (the bounded raw capture of the response
     * body, may be null/empty) is stored as the response payload file (
     * F010/F024) and the matching `responseRawPath` column is updated.
     */
    fun applyResponse(transaction: Transaction, rawBytes: ByteArray? = null): Boolean

    /** Deletes rows with `requestDate <= threshold`; returns the deleted count. */
    fun deleteBefore(threshold: Long): Int

    /** Highest row id, or 0 when the table is empty. */
    fun maxId(): Long

    fun close()
}
