package dev.chuckest.internal.ui

import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView
import dev.chuckest.R
import dev.chuckest.internal.format.BodyFormatter
import dev.chuckest.internal.image.CheckerboardDrawable
import dev.chuckest.internal.search.SearchHighlighter
import dev.chuckest.internal.search.SearchMatch
import dev.chuckest.internal.support.DisplayLineChunker

/**
 * Item types for the payload ListView (F035, F040, F043).
 *
 * - [HeaderItem]: formatted header block ("Name: Value" lines, bold names).
 * - [BodyLineItem]: one display line of the body (≤500 chars, F043).
 * May carry JSON syntax-highlight spans.
 * - [StatusItem]: informational message (empty, omitted, truncated, failed).
 * - [ImageItem]: decoded response image (F035 image support).
 */
internal sealed class PayloadItem {
    data class HeaderItem(val text: SpannableStringBuilder) : PayloadItem()
    /** Mutable so search highlighting can repaint the line in place (F041). */
    data class BodyLineItem(var text: SpannableStringBuilder) : PayloadItem()
    data class StatusItem(val text: String) : PayloadItem()
    /**
     * Decoded preview image; [luminance] selects the checkerboard tint
     * (F044/F045). The adapter owns the bitmap lifecycle.
     */
    data class ImageItem(val bitmap: Bitmap, val luminance: Double?) : PayloadItem()
}

/**
 * Recyclable [BaseAdapter] for the request/response payload ListView.
 *
 * Implements F035 (headers + body in a recyclable list), F040 (selectable
 * text) and F043 (long-line chunking with span preservation).
 *
 * View types:
 * - TYPE_TEXT (0): TextView for headers, body lines and status messages.
 * - TYPE_IMAGE (1): ImageView for image payloads.
 */
internal class PayloadAdapter : BaseAdapter() {

    private val items = mutableListOf<PayloadItem>()

    /** Replaces the item list and notifies the ListView. */
    fun setItems(newItems: List<PayloadItem>) {
        // The adapter owns decoded image bitmaps: recycle the replaced ones
        // (F044: no image leak across detail refreshes).
        items.forEach { item ->
            if (item is PayloadItem.ImageItem) item.bitmap.recycle()
        }
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    /**
     * Swaps the placeholder at [index] (a loading StatusItem) for the decoded
     * [PayloadItem.ImageItem], recycling any previous image at that slot.
     */
    fun replaceWithImage(index: Int, bitmap: Bitmap, luminance: Double?) {
        if (index !in items.indices) {
            bitmap.recycle()
            return
        }
        items[index] = PayloadItem.ImageItem(bitmap, luminance)
        notifyDataSetChanged()
    }

    /** Swaps the item at [index] for a status message (e.g. decode failure). */
    fun replaceWithStatus(index: Int, text: String) {
        if (index !in items.indices) return
        items[index] = PayloadItem.StatusItem(text)
        notifyDataSetChanged()
    }

    /** Recycles every owned image bitmap (detail close, F044 no leak). */
    fun releaseImages() {
        items.forEach { item ->
            if (item is PayloadItem.ImageItem) item.bitmap.recycle()
        }
    }

    fun itemCount(): Int = items.size

    /** True when the list contains at least one real body line (searchable). */
    fun hasBodyLines(): Boolean = items.any { it is PayloadItem.BodyLineItem }

    /** Plain texts of the body lines, in item order (search input, F041). */
    fun bodyLineTexts(): List<String> =
        items.mapNotNull { item -> (item as? PayloadItem.BodyLineItem)?.text?.toString() }

    /**
     * Applies a completed search result to the body lines (F041/F042).
     *
     * Runs on the caller thread after the background search finished; paints
     * every match with the neutral highlight colors and the current match
     * with the distinct active-match background. Spans from an earlier query
     * are cleared first, and JSON syntax spans are preserved.
     */
    fun applySearchState(
        matches: List<SearchMatch>,
        currentIndex: Int,
        queryLength: Int,
        backgroundColor: Int,
        foregroundColor: Int,
        currentBackgroundColor: Int,
    ) {
        clearSearchState()
        var changed = false
        matches.forEach { match ->
            val item = items.getOrNull(match.lineIndex) as? PayloadItem.BodyLineItem ?: return@forEach
            SearchHighlighter.applyAll(item.text, listOf(match.charOffset), backgroundColor, foregroundColor)
            changed = true
        }
        if (currentIndex in matches.indices) {
            val current = matches[currentIndex]
            val item = items.getOrNull(current.lineIndex) as? PayloadItem.BodyLineItem
            if (item != null) {
                // Upstream parity: the active match gets an extra span layer —
                // the later-added background wins visually, syntax spans stay.
                SearchHighlighter.applyCurrent(
                    item.text,
                    current.charOffset,
                    queryLength,
                    currentBackgroundColor,
                    foregroundColor,
                )
                changed = true
            }
        }
        if (changed) notifyDataSetChanged()
    }

    /**
     * Removes every search span from all body lines, keeping syntax colors.
     */
    fun clearSearchState() {
        var changed = false
        items.forEach { item ->
            if (item is PayloadItem.BodyLineItem) {
                if (SearchHighlighter.clearSearchSpans(item.text) > 0) changed = true
            }
        }
        if (changed) notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): Any = items[position]
    override fun getItemId(position: Int): Long = position.toLong()
    override fun hasStableIds(): Boolean = true
    override fun getViewTypeCount(): Int = 2

    override fun getItemViewType(position: Int): Int =
        if (items[position] is PayloadItem.ImageItem) TYPE_IMAGE else TYPE_TEXT

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val item = items[position]
        val context = parent.context
        return when (item) {
            is PayloadItem.ImageItem -> {
                val iv = convertView as? ImageView ?: ImageView(context).apply {
                    setPadding(dp(16, context), dp(16, context), dp(16, context), dp(16, context))
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    isClickable = false
                }
                iv.setImageBitmap(item.bitmap)
                // F045: checkerboard background tinted by image luminance
                // (dark squares on light images, light squares on dark ones).
                iv.background = item.luminance?.let { luminance ->
                    if (luminance < CheckerboardDrawable.LUMINANCE_THRESHOLD) {
                        CheckerboardDrawable.createPattern(
                            context,
                            R.color.chuckest_chessboard_even_square_light,
                            R.color.chuckest_chessboard_odd_square_light,
                            R.dimen.chuckest_checkerboard_grid,
                        )
                    } else {
                        CheckerboardDrawable.createPattern(
                            context,
                            R.color.chuckest_chessboard_even_square_dark,
                            R.color.chuckest_chessboard_odd_square_dark,
                            R.dimen.chuckest_checkerboard_grid,
                        )
                    }
                }
                iv
            }
            else -> {
                val tv = convertView as? TextView ?: TextView(context).apply {
                    setPadding(dp(16, context), dp(8, context), dp(16, context), dp(8, context))
                    textSize = 13f
                    setTextIsSelectable(true)
                    setLongClickable(true)
                }
                when (item) {
                    is PayloadItem.HeaderItem -> {
                        tv.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        tv.setTextColor(resolveThemeColor(context, android.R.attr.textColorPrimary, 0xFF333333.toInt()))
                        tv.text = item.text
                    }
                    is PayloadItem.BodyLineItem -> {
                        tv.typeface = Typeface.MONOSPACE
                        tv.setTextColor(resolveThemeColor(context, android.R.attr.textColorPrimary, 0xFF000000.toInt()))
                        tv.text = item.text
                    }
                    is PayloadItem.StatusItem -> {
                        tv.typeface = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
                        tv.gravity = android.view.Gravity.CENTER
                        tv.setTextColor(resolveThemeColor(context, android.R.attr.textColorSecondary, 0xFF999999.toInt()))
                        tv.text = item.text
                    }
                    else -> { tv.text = "" }
                }
                tv
            }
        }
    }

    private fun dp(value: Int, context: android.content.Context): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    /** Resolves a theme color attribute with a safe fallback (F046 contrast). */
    private fun resolveThemeColor(context: android.content.Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (context.theme.resolveAttribute(attr, tv, true) &&
            tv.type >= TypedValue.TYPE_FIRST_COLOR_INT &&
            tv.type <= TypedValue.TYPE_LAST_COLOR_INT
        ) {
            return tv.data
        }
        return fallback
    }

    companion object {
        private const val TYPE_TEXT = 0
        private const val TYPE_IMAGE = 1
    }
}

// ---------------------------------------------------------------------------
// Span-preserving display-line chunking (F043)
// ---------------------------------------------------------------------------

/**
 * Splits [text] into display lines of at most [threshold] characters using
 * [DisplayLineChunker] (single source of truth for the 500-char rule), and
 * preserves [Spanned] spans across chunk boundaries (F043).
 *
 * Real newlines end a line. A line longer than [threshold] is cut into parts
 * of at most [threshold] characters, never splitting a surrogate pair. No
 * characters are lost, so copy/search across chunk boundaries still works.
 *
 * When [text] is a [Spanned] (e.g. JSON highlight output), overlapping
 * spans are relocated to the correct positions in each chunk.
 *
 * Mirrors the upstream `TransactionPayloadFragment.lines` +
 * `SpannableStringExtension.spannableChunked` (threshold 500).
 */
internal fun spannedDisplayLines(
    text: CharSequence,
    threshold: Int = BodyFormatter.CHUNK_THRESHOLD,
): List<SpannableStringBuilder> {
    if (text.isEmpty()) return emptyList()
    return DisplayLineChunker.lineRanges(text.toString(), threshold).map { range ->
        val chunk = SpannableStringBuilder(text.subSequence(range.start, range.end))
        if (text is Spanned) {
            for (span in text.getSpans(0, text.length, Any::class.java)) {
                val spanStart = text.getSpanStart(span)
                val spanEnd = text.getSpanEnd(span)
                if (spanStart < range.end && spanEnd > range.start) {
                    val newStart = (spanStart - range.start).coerceAtLeast(0)
                    val newEnd = (spanEnd - range.start).coerceAtMost(chunk.length)
                    if (newStart < newEnd) {
                        chunk.setSpan(span, newStart, newEnd, text.getSpanFlags(span))
                    }
                }
            }
        }
        chunk
    }
}
