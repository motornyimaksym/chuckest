package dev.chuckest.internal.search

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan

/**
 * Search highlight spans (F041/F042).
 *
 * Dedicated subclasses let [clearSearchSpans] remove only search markup while
 * preserving the JSON syntax foreground spans applied by
 * [dev.chuckest.internal.format.JsonHighlighter] (F038 colors are never
 * removed by a search reset — upstream parity with
 * `TransactionBodyAdapter.clearHighlightSpans`, which keeps the syntax spans).
 */
internal class SearchBackgroundSpan(color: Int) : BackgroundColorSpan(color)
internal class SearchForegroundSpan(color: Int) : ForegroundColorSpan(color)
internal class SearchUnderlineSpan : UnderlineSpan()

/**
 * Applies and clears the search highlight spans on body-line text (F041/F042).
 *
 * Upstream parity (`SearchHighlightUtil.kt`): every match is marked with an
 * underline, a foreground color and a background color; the currently
 * navigated match uses a distinct background color so it stands out.
 */
internal object SearchHighlighter {

    /**
     * Marks every occurrence in [matches] (offsets into [builder]) with the
     * given [backgroundColor]/[foregroundColor] pair.
     */
    fun applyAll(
        builder: SpannableStringBuilder,
        matches: List<Int>,
        backgroundColor: Int,
        foregroundColor: Int,
    ) {
        for (start in matches) {
            applyOne(builder, start, builder.length, backgroundColor, foregroundColor)
        }
    }

    /**
     * Marks the single current match (F042 active-match highlight).
     */
    fun applyCurrent(
        builder: SpannableStringBuilder,
        charOffset: Int,
        queryLength: Int,
        backgroundColor: Int,
        foregroundColor: Int,
    ) {
        applyOne(builder, charOffset, charOffset + queryLength, backgroundColor, foregroundColor)
    }

    private fun applyOne(
        builder: SpannableStringBuilder,
        start: Int,
        end: Int,
        backgroundColor: Int,
        foregroundColor: Int,
    ) {
        val safeStart = start.coerceIn(0, builder.length)
        val safeEnd = end.coerceIn(safeStart, builder.length)
        if (safeStart >= safeEnd) return
        builder.setSpan(SearchUnderlineSpan(), safeStart, safeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.setSpan(
            SearchForegroundSpan(foregroundColor),
            safeStart, safeEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        builder.setSpan(
            SearchBackgroundSpan(backgroundColor),
            safeStart, safeEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }

    /**
     * Removes every search span from [builder]; syntax spans survive.
     *
     * @return the number of removed spans.
     */
    fun clearSearchSpans(builder: SpannableStringBuilder): Int {
        var removed = 0
        for (span in builder.getSpans(0, builder.length, Any::class.java)) {
            if (span is SearchUnderlineSpan ||
                span is SearchForegroundSpan ||
                span is SearchBackgroundSpan
            ) {
                builder.removeSpan(span)
                removed++
            }
        }
        return removed
    }
}
