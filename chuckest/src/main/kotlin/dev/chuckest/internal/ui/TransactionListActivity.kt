package dev.chuckest.internal.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import dev.chuckest.R
import dev.chuckest.internal.collection.CollectorDispatcher
import dev.chuckest.internal.collection.TransactionListener
import dev.chuckest.internal.model.TransactionTuple
import dev.chuckest.internal.export.EXPORT_CREATOR_VERSION
import dev.chuckest.internal.export.ExportFiles
import dev.chuckest.internal.export.ExportShare
import dev.chuckest.internal.export.HarExporter
import dev.chuckest.internal.export.LogExporter
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.storage.TransactionStore
import dev.chuckest.internal.support.ChuckestRuntime

/**
 * Live inspector transaction list on platform Views.
 *
 * F032: rows are metadata-only [TransactionTuple] projections, newest first;
 * new capture events invalidate the list only while the screen is active,
 * and frequent invalidations are coalesced into a single background
 * re-read (main-`Handler` callbacks, lifecycle unsubscribe per ARCHITECTURE).
 * Loading/empty/error states are distinct; an empty *search* result is
 * never presented as "no transactions captured".
 *
 * F033: the search box parses the query with [ListFilter] (blank → all,
 * digits-only → responseCode prefix, other text → path/GraphQL substring);
 * the query itself is never interpolated into SQL.
 *
 * F034: long press starts selection mode (selecting the row), taps toggle
 * while in the mode, taps navigate to the detail while out of it. The
 * selected ID set and the raw query survive recreation via
 * [onSaveInstanceState]; stale IDs (rows deleted meanwhile) are pruned
 * against the store without crashing.
 *
 * F028/F029: "Clear all" / "Delete selected" go through a concrete
 * confirmation panel; deletes operate on a frozen ID snapshot so a capture
 * committed in the meantime is never removed.
 *
 * F047: row tap navigates to [TransactionDetailsActivity] by row ID —
 * never a serialized body.
 */
internal open class TransactionListActivity : Activity() {

    private var store: TransactionStore? = null

    private lateinit var listView: ListView
    private lateinit var searchBox: EditText
    private lateinit var deleteSelectedButton: Button
    private lateinit var clearAllButton: Button
    private lateinit var emptyView: TextView
    private lateinit var loadingView: View
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var confirmPanel: View
    private lateinit var confirmMessage: TextView
    private lateinit var confirmOkButton: Button
    private lateinit var confirmCancelButton: Button
    private lateinit var adapter: TransactionListAdapter

    // export actions
    private lateinit var exportTxtBtn: Button
    private lateinit var exportHarBtn: Button
    private lateinit var saveTxtBtn: Button
    private lateinit var saveHarBtn: Button
    private var pendingSaveFile: java.io.File? = null
    private var exportBusy = false
    @Volatile private var destroyed = false
    private var pendingSaveFileName: String = "transactions.log"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private var rows: List<TransactionTuple> = emptyList()
    private var rawQuery: String = ""
    private var selection = LinkedHashSet<Long>()
    private var refreshSequence = 0
    private var pendingRefresh = false
    private var hasLoaded = false
    private var confirmAction: (() -> Unit)? = null
    private var restoreScrollTo: Int = -1

    private val coalesceRefresh = Runnable {
        pendingRefresh = false
        refresh()
    }

    private val changeListener = object : TransactionListener {
        override fun onTransactionsChanged() {
            // Callback arrives on the main Looper; coalesce bursts of
            // invalidations into one re-read (F032).
            if (pendingRefresh) return
            pendingRefresh = true
            mainHandler.postDelayed(coalesceRefresh, INVALIDATION_DEBOUNCE_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.chuckest_activity_list)
        dev.chuckest.internal.support.EdgeToEdge.apply(this, findViewById(android.R.id.content))
        listView = findViewById(R.id.chuckest_list)
        searchBox = findViewById(R.id.chuckest_search)
        deleteSelectedButton = findViewById(R.id.chuckest_delete_selected)
        clearAllButton = findViewById(R.id.chuckest_clear_all)
        emptyView = findViewById(R.id.chuckest_empty)
        loadingView = findViewById(R.id.chuckest_loading)
        errorView = findViewById(R.id.chuckest_error)
        errorText = findViewById(R.id.chuckest_error_text)
        confirmPanel = findViewById(R.id.chuckest_confirm)
        confirmMessage = findViewById(R.id.chuckest_confirm_message)
        confirmOkButton = findViewById(R.id.chuckest_confirm_ok)
        confirmCancelButton = findViewById(R.id.chuckest_confirm_cancel)

        workerThread = HandlerThread("chuckest-list").also { it.start() }
        workerHandler = Handler(workerThread!!.looper)

        adapter = TransactionListAdapter()
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            onRowTapped(adapter.getItemId(position))
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            onRowLongPressed(adapter.getItemId(position))
            true
        }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                rawQuery = s?.toString().orEmpty()
                refresh()
            }
        })
        deleteSelectedButton.setOnClickListener {
            if (selection.isNotEmpty()) {
                showConfirm(
                    getString(R.string.chuckest_delete_selected_message, selection.size),
                ) { deleteSelected(selection.toSet()) }
            }
        }
        clearAllButton.setOnClickListener {
            if (rows.isNotEmpty()) {
                showConfirm(getString(R.string.chuckest_clear_all_message)) { clearAll() }
            }
        }
        findViewById<Button>(R.id.chuckest_retry).setOnClickListener { refresh() }
        exportTxtBtn = findViewById(R.id.chuckest_export_txt)
        exportHarBtn = findViewById(R.id.chuckest_export_har)
        saveTxtBtn = findViewById(R.id.chuckest_save_txt)
        saveHarBtn = findViewById(R.id.chuckest_save_har)
        exportTxtBtn.setOnClickListener { exportAsFile(isHar = false) }
        exportHarBtn.setOnClickListener { exportAsFile(isHar = true) }
        saveTxtBtn.setOnClickListener { openSaveDocument(isHar = false) }
        saveHarBtn.setOnClickListener { openSaveDocument(isHar = true) }
        confirmOkButton.setOnClickListener {
            val action = confirmAction
            hideConfirm()
            action?.invoke()
        }
        confirmCancelButton.setOnClickListener { hideConfirm() }

        if (savedInstanceState != null) {
            rawQuery = savedInstanceState.getString(KEY_QUERY).orEmpty()
            selection = (savedInstanceState.getLongArray(KEY_SELECTED_IDS) ?: LongArray(0))
                .toCollection(LinkedHashSet())
            restoreScrollTo = savedInstanceState.getInt(KEY_LIST_POSITION, -1)
        }
        searchBox.setText(rawQuery)
        updateActionButtons()
    }

    override fun onResume() {
        super.onResume()
        dev.chuckest.internal.notification.InspectorForeground.isInForeground = true
        // Subscribe only while the screen is active (ARCHITECTURE). Dispatcher
        // creation can fail (e.g. a corrupt database); the refresh below
        // surfaces that in the error state, so keep the subscription
        // best-effort (F032).
        dispatcher()?.addTransactionListener(changeListener)
        refresh()
    }

    override fun onPause() {
        super.onPause()
        dev.chuckest.internal.notification.InspectorForeground.isInForeground = false
        dispatcher()?.removeTransactionListener(changeListener)
        mainHandler.removeCallbacks(coalesceRefresh)
        pendingRefresh = false
    }

    /**
     * Resolves the registered collector's dispatcher without letting a
     * failing dispatcher/DB creation crash the screen (best-effort, F032).
     */
    private fun dispatcher(): CollectorDispatcher? =
        ChuckestRuntime.collector?.let { c -> runCatching { c.dispatcher }.getOrNull() }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(coalesceRefresh)
        workerHandler?.removeCallbacksAndMessages(null)
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        // Release the store (and its SQLite connection) with the screen; the
        // next launch opens a fresh handle (F032: no leaked connections).
        store?.close()
        store = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_QUERY, rawQuery)
        outState.putLongArray(KEY_SELECTED_IDS, selection.toLongArray())
        outState.putInt(KEY_LIST_POSITION, listView.firstVisiblePosition)
    }

    // ------------------------------------------------------------------
    // multi-transaction export/share/save (selected when any, else all)
    // ------------------------------------------------------------------

    private fun exportAsFile(isHar: Boolean) = prepareExport(isHar, save = false)
    private fun openSaveDocument(isHar: Boolean) = prepareExport(isHar, save = true)

    private fun prepareExport(isHar: Boolean, save: Boolean) {
        if (exportBusy) return
        val ids = if (selection.isEmpty()) null else selection.toList()
        exportBusy = true
        setExportEnabled(false)
        workerHandler?.post {
            val result = try {
                TransactionStore(applicationContext).use { st ->
                    dev.chuckest.internal.export.StreamingExporter.export(
                        applicationContext, st, if (isHar) dev.chuckest.api.ExportFormat.HAR else dev.chuckest.api.ExportFormat.LOG,
                        selectedIds = ids, cancelled = { destroyed },
                    )
                }
            } catch (_: Exception) { null }
            mainHandler.post {
                exportBusy = false
                if (destroyed || isFinishing) return@post
                setExportEnabled(true)
                if (result == null) {
                    Toast.makeText(this, R.string.chuckest_export_no_file, Toast.LENGTH_SHORT).show()
                    return@post
                }
                if (result.partial) Toast.makeText(this, R.string.chuckest_export_partial, Toast.LENGTH_LONG).show()
                if (save) {
                    pendingSaveFile = result.file
                    pendingSaveFileName = if (isHar) "transactions.har" else "transactions.log"
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (isHar) "application/json" else "text/plain"
                        putExtra(Intent.EXTRA_TITLE, pendingSaveFileName)
                    }
                    try { startActivityForResult(intent, REQUEST_SAVE_EXPORT) }
                    catch (_: Exception) { Toast.makeText(this, R.string.chuckest_save_failed, Toast.LENGTH_SHORT).show() }
                } else {
                    val intent = ExportShare.shareAsFile(this, result.file, getString(R.string.chuckest_share_title), "Chuckest export", "transactions")
                    try {
                        if (intent != null) startActivity(intent)
                        else Toast.makeText(this, R.string.chuckest_export_no_file, Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) { Toast.makeText(this, R.string.chuckest_export_no_file, Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }

    private fun setExportEnabled(enabled: Boolean) {
        listOf(exportTxtBtn, exportHarBtn, saveTxtBtn, saveHarBtn).forEach { it.isEnabled = enabled }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SAVE_EXPORT || resultCode != RESULT_OK) return
        val uri = data?.data
        val file = pendingSaveFile
        if (uri == null || file == null) {
            Toast.makeText(this, R.string.chuckest_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        workerHandler?.post {
            val ok = try {
                require(file.length() <= ExportFiles.MAX_EXPORT_BYTES)
                val output = contentResolver.openOutputStream(uri) ?: error("No output stream")
                output.use { out -> file.inputStream().use { it.copyTo(out, 8192) } }
                true
            } catch (_: Exception) { false }
            mainHandler.post {
                if (!destroyed) Toast.makeText(this, if (ok) R.string.chuckest_file_saved else R.string.chuckest_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Re-reads the filtered list on the worker thread and applies the result
     * on the main thread. A failed read (e.g. a corrupt or missing database
     * file) drops the stale store handle and shows the error state; [refresh]
     * retries with a fresh handle. Stale results are discarded by sequence.
     */
    private fun refresh() {
        val seq = ++refreshSequence
        val query = rawQuery
        val filter = ListFilter.parse(query)
        val selectionSnapshot = if (selection.isEmpty()) null else selection.toSet()
        if (!hasLoaded) showLoading()
        val handler = workerHandler ?: return
        handler.post {
            val result = try {
                val st = ensureStore()
                val list = when (filter.kind) {
                    ListFilter.Kind.NONE -> st.listMetadata()
                    else -> st.listFiltered(filter.codePrefix, filter.textQuery)
                }
                val aliveSelection = selectionSnapshot?.let {
                    st.getSelected(it).map { t -> t.id }.toSet()
                }
                list to aliveSelection
            } catch (t: Throwable) {
                // A corrupt DB file or schema error: forget the handle so the
                // next refresh (retry button) starts from a fresh open.
                store = null
                null
            }
            mainHandler.post {
                if (seq != refreshSequence) return@post
                hasLoaded = true
                loadingView.visibility = View.GONE
                val value = result
                if (value == null) {
                    errorText.setText(R.string.chuckest_list_error)
                    errorView.visibility = View.VISIBLE
                    listView.visibility = View.GONE
                    emptyView.visibility = View.GONE
                } else {
                    errorView.visibility = View.GONE
                    listView.visibility = View.VISIBLE
                    rows = value.first
                    // Stale IDs (deleted meanwhile by retention or a
                    // parallel clear) are pruned without crashing (F034).
                    selection.retainAll(value.second ?: emptySet())
                    adapter.setData(rows)
                    adapter.setSelection(selection)
                    if (restoreScrollTo >= 0) {
                        listView.setSelection(restoreScrollTo)
                        restoreScrollTo = -1
                    }
                    updateActionButtons()
                    updateEmptyState()
                }
            }
        }
    }

    private fun ensureStore(): TransactionStore {
        var s = store
        if (s == null) {
            s = TransactionStore(applicationContext).also { store = it }
        }
        return s
    }

    // ------------------------------------------------------------------
    // Selection (F034)
    // ------------------------------------------------------------------

    private fun onRowTapped(id: Long) {
        if (selection.isEmpty()) {
            openDetail(id)
        } else {
            toggleSelection(id)
        }
    }

    private fun onRowLongPressed(id: Long) {
        // Long press starts selection mode by selecting the row (upstream
        // startSelection); inside the mode it toggles.
        toggleSelection(id)
    }

    private fun toggleSelection(id: Long) {
        if (id in selection) selection.remove(id) else selection.add(id)
        adapter.rebind(id)
        updateActionButtons()
    }

    private fun openDetail(id: Long) {
        val intent = Intent(this, TransactionDetailsActivity::class.java)
            .putExtra(TransactionDetailsActivity.EXTRA_TRANSACTION_ID, id)
        startActivity(intent)
    }

    private fun updateActionButtons() {
        val inSelection = selection.isNotEmpty()
        deleteSelectedButton.isEnabled = inSelection
        deleteSelectedButton.text =
            if (inSelection) getString(R.string.chuckest_delete_selected_count, selection.size)
            else getString(R.string.chuckest_delete_selected)
        clearAllButton.isEnabled = rows.isNotEmpty()
    }

    // ------------------------------------------------------------------
    // Delete operations (F028, F029)
    // ------------------------------------------------------------------

    private fun deleteSelected(ids: Set<Long>) {
        if (ids.isEmpty()) return
        selection.clear()
        adapter.setSelection(selection)
        updateActionButtons()
        workerHandler?.post {
            // Frozen snapshot: captures committed meanwhile are untouched.
            try { ensureStore().deleteSelected(ids) } catch (_: Exception) {
                mainHandler.post { if (!destroyed) Toast.makeText(this, R.string.chuckest_list_error, Toast.LENGTH_SHORT).show() }
            }
            mainHandler.post { if (!destroyed) refresh() }
        }
    }

    private fun clearAll() {
        selection.clear()
        adapter.setSelection(selection)
        updateActionButtons()
        workerHandler?.post {
            try { ensureStore().deleteAll() } catch (_: Exception) {
                mainHandler.post { if (!destroyed) Toast.makeText(this, R.string.chuckest_list_error, Toast.LENGTH_SHORT).show() }
            }
            mainHandler.post { if (!destroyed) refresh() }
        }
    }

    // ------------------------------------------------------------------
    // Confirmation panel (concrete dialog, no AppCompat dependency)
    // ------------------------------------------------------------------

    private fun showConfirm(message: String, action: () -> Unit) {
        confirmMessage.text = message
        confirmAction = action
        confirmPanel.visibility = View.VISIBLE
    }

    private fun hideConfirm() {
        confirmPanel.visibility = View.GONE
        confirmAction = null
    }

    // ------------------------------------------------------------------
    // States (F032, F047)
    // ------------------------------------------------------------------

    private fun showLoading() {
        loadingView.visibility = View.VISIBLE
        listView.visibility = View.GONE
        emptyView.visibility = View.GONE
        errorView.visibility = View.GONE
    }

    private fun updateEmptyState() {
        if (rows.isNotEmpty()) {
            emptyView.visibility = View.GONE
            return
        }
        // An empty filter result must not look like "no interceptor" (F032).
        emptyView.text =
            if (ListFilter.parse(rawQuery).kind != ListFilter.Kind.NONE)
                getString(R.string.chuckest_empty_no_matches, rawQuery)
            else
                getString(R.string.chuckest_empty_no_transactions)
        emptyView.visibility = View.VISIBLE
    }

    private companion object {
        const val KEY_QUERY = "chuckest.list.query"
        const val KEY_SELECTED_IDS = "chuckest.list.selectedIds"
        const val KEY_LIST_POSITION = "chuckest.list.position"
        const val INVALIDATION_DEBOUNCE_MS = 200L
        const val REQUEST_SAVE_EXPORT = 2001
    }
}
