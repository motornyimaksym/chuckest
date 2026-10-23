package dev.chuckest.api

/**
 * Export formats for [ChuckestCollector.writeTransactions].
 *
 * [LOG] — plain-text log of request/response metadata and bodies.
 * [HAR] — HTTP Archive 1.2 document.
 *
 * No-op declaration: identical public contract to the full implementation.
 */
public enum class ExportFormat(public val extension: String) {
    LOG("log"),
    HAR("har"),
}
