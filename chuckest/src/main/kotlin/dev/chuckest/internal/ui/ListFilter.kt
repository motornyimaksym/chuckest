package dev.chuckest.internal.ui

/**
 * Parsed list search query (F033).
 *
 * Mirrors the pinned upstream `MainViewModel` policy:
 * - blank/empty query: [Kind.NONE] — every row is shown;
 * - digits-only query: [Kind.CODE] — the digits are a decimal
 * [responseCode] prefix (`2` matches 200-299, `20` matches 200-209,
 * `404` matches exactly 404);
 * - any other text: [Kind.TEXT] — substring match against the path or the
 * detected GraphQL operation name (upstream single-text search, LIKE is
 * case-insensitive for ASCII by platform default).
 *
 * There is intentionally no full-body history search (F033).
 *
 * Pure value object with no Android types: unit-testable on the JVM.
 */
internal class ListFilter private constructor(
    val kind: Kind,
    val codePrefix: String?,
    val textQuery: String?,
) {

    enum class Kind { NONE, CODE, TEXT }

    val isBlank: Boolean
        get() = kind == Kind.NONE

    companion object {
        private val NONE = ListFilter(Kind.NONE, null, null)

        fun parse(query: String): ListFilter =
            when {
                query.isBlank() -> NONE
                query.all { it.isDigit() } -> ListFilter(Kind.CODE, query, null)
                else -> ListFilter(Kind.TEXT, null, query)
            }
    }
}
