package dev.chuckest.internal.ui

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import dev.chuckest.R
import dev.chuckest.internal.model.TransactionTuple
import dev.chuckest.internal.support.formatBytes
import java.text.DateFormat
import java.util.Date

/**
 * Metadata-only row adapter for the transaction list (F032).
 *
 * Rows bind [TransactionTuple] — the 14-column live-list projection without
 * body columns (ARCHITECTURE: «Великі bytes не завантажуються до live-list
 * projection»). Row Views are recycled: [getView] inflates only when
 * [convertView] is `null`; [viewsCreated] vs [getViewCalls] record the
 * reuse behavior checked by the UI tests.
 *
 * Status colors follow the pinned upstream adapter: failed/error red,
 * 5xx orange, 4xx amber, 3xx blue, completed-default, in-flight gray.
 * No AndroidX/AppCompat/Material — platform Views only.
 */
internal class TransactionListAdapter : BaseAdapter() {

    private var items: List<TransactionTuple> = emptyList()
    private var selected: Set<Long> = emptySet()
    private val timeFormat: DateFormat = DateFormat.getTimeInstance()

    /** Number of row Views inflated (recycling diagnostics). */
    var viewsCreated: Int = 0
        private set

    /** Total [getView] invocations (recycling diagnostics). */
    var getViewCalls: Int = 0
        private set

    /** Replaces the row set; caller refreshes afterwards. */
    fun setData(items: List<TransactionTuple>) {
        this.items = items
        notifyDataSetChanged()
    }

    /** Sets the highlighted selection set. */
    fun setSelection(ids: Set<Long>) {
        selected = ids
        notifyDataSetChanged()
    }

    /** Cached themed row background (resolved once from the row context). */
    private var defaultRowBackground: Drawable? = null
    private var defaultRowBackgroundResolved = false

    /** Rebinds a single row after a selection toggle (F034, no list jump). */
    fun rebind(id: Long) {
        // BaseAdapter has no per-row invalidate API (that is RecyclerView);
        // notifyDataSetChanged keeps the scroll position and only rebinds
        // visible rows, so toggling a selection does not jump the list.
        notifyDataSetChanged()
    }

    /**
     * The platform selectable-item background is a theme attribute, not a
     * drawable resource: it must be resolved from the current theme (no
     * AppCompat allowed in production code).
     */
    private fun defaultRowBackground(context: Context): Drawable? {
        if (!defaultRowBackgroundResolved) {
            val attrs = intArrayOf(android.R.attr.selectableItemBackground)
            val ta = context.obtainStyledAttributes(attrs)
            @Suppress("DEPRECATION")
            defaultRowBackground = ta.getDrawable(0)
            ta.recycle()
            defaultRowBackgroundResolved = true
        }
        return defaultRowBackground
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): Any = items[position]

    override fun getItemId(position: Int): Long = items[position].id

    override fun hasStableIds(): Boolean = true

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        getViewCalls++
        val row: View
        if (convertView == null) {
            viewsCreated++
            row = LayoutInflater.from(parent.context)
                .inflate(R.layout.chuckest_list_item_transaction, parent, false)
            row.tag = RowRefs(
                path = row.findViewById(R.id.chuckest_row_path),
                code = row.findViewById(R.id.chuckest_row_code),
                host = row.findViewById(R.id.chuckest_row_host),
                time = row.findViewById(R.id.chuckest_row_time),
                duration = row.findViewById(R.id.chuckest_row_duration),
                size = row.findViewById(R.id.chuckest_row_size),
                graphql = row.findViewById(R.id.chuckest_row_graphql),
            )
        } else {
            row = convertView
        }
        bind(row, row.tag as RowRefs, items[position])
        return row
    }

    private fun bind(row: View, r: RowRefs, t: TransactionTuple) {
        // Selection highlight (F034).
        if (t.id in selected) {
            row.setBackgroundColor(COLOR_SELECTED_BG)
        } else {
            row.background = defaultRowBackground(row.context)
        }

        val color = statusColor(t)
        r.path.setTextColor(color)
        r.path.text = listOfNotNull(t.method, t.path).joinToString(" ")
        r.host.text = t.host.orEmpty()

        if (t.graphQlDetected) {
            r.graphql.visibility = View.VISIBLE
            r.graphql.text = "GraphQL: " + (t.graphQlOperationName ?: "unnamed operation")
        } else {
            r.graphql.visibility = View.GONE
        }

        val completed = t.responseCode != null
        r.code.setTextColor(color)
        r.code.text = when {
            t.error != null -> "!!!"
            completed -> t.responseCode.toString()
            else -> ""
        }
        r.time.text = timeFormat.format(Date(t.requestDate ?: 0L))
        r.duration.text = if (completed && t.tookMs != null) "${t.tookMs} ms" else ""
        val total = (t.requestPayloadSize ?: 0L) + (t.responsePayloadSize ?: 0L)
        r.size.text = if (completed) formatBytes(total) else ""
    }

    private fun statusColor(t: TransactionTuple): Int = when {
        t.error != null -> COLOR_ERROR
        t.responseCode == null -> COLOR_REQUESTED
        t.responseCode!! >= 500 -> COLOR_5XX
        t.responseCode!! >= 400 -> COLOR_4XX
        t.responseCode!! >= 300 -> COLOR_3XX
        else -> COLOR_OK
    }

    private class RowRefs(
        val path: TextView,
        val code: TextView,
        val host: TextView,
        val time: TextView,
        val duration: TextView,
        val size: TextView,
        val graphql: TextView,
    )

    private companion object {
        const val COLOR_ERROR = 0xFFC62828.toInt()
        const val COLOR_REQUESTED = 0xFF757575.toInt()
        const val COLOR_5XX = 0xFFE65100.toInt()
        const val COLOR_4XX = 0xFFEF6C00.toInt()
        const val COLOR_3XX = 0xFF1565C0.toInt()
        const val COLOR_OK = 0xFF212121.toInt()
        const val COLOR_SELECTED_BG = 0x1F2196F3.toInt()
    }
}
