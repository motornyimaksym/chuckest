package dev.chuckest.internal.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import dev.chuckest.R
import dev.chuckest.internal.collection.CollectorDispatcher
import dev.chuckest.internal.collection.TransactionListener
import dev.chuckest.internal.export.CurlExporter
import dev.chuckest.internal.export.EXPORT_CREATOR_VERSION
import dev.chuckest.internal.export.ExportFiles
import dev.chuckest.internal.export.ExportShare
import dev.chuckest.internal.export.HarExporter
import dev.chuckest.internal.export.LogExporter
import dev.chuckest.internal.format.BodyFormatter
import dev.chuckest.internal.format.JsonHighlighter
import dev.chuckest.internal.image.ImagePreviewDecoder
import dev.chuckest.internal.model.Transaction
import dev.chuckest.internal.search.BodySearchIndex
import dev.chuckest.internal.search.SearchMatch
import dev.chuckest.internal.storage.TransactionStore
import dev.chuckest.internal.support.ChuckestRuntime
import dev.chuckest.internal.support.FormattedUrl
import dev.chuckest.internal.support.formatBytes
import java.text.DateFormat
import java.util.Date

/**
 * Transaction details screen with three tabs: Overview, Request, Response (F035).
 *
 * - Loads the transaction by ID from the store on a worker thread (F047).
 * - Shows URL, peer IP, method, protocol, status, TLS, timestamps, duration,
 * and sizes in the Overview tab.
 * - Encoded/decoded URL toggle (F037), visible only when the two forms differ.
 * - Request/Response tabs display headers and formatted body in a recyclable
 * line list (F043), with long lines chunked at 500 characters without losing
 * JSON syntax-highlight spans.
 * - Raw and formatted copy actions for request and response bodies, plus
 * header copy (F040). Clipboard text is plain — no markup spans.
 * - In-process remembered tab (F036): the last selected tab index is kept in
 * a companion-object field (lost on process death, matching the pinned
 * upstream behaviour). No Activity reference is stored.
 * - While the screen is active it subscribes to capture invalidations so an
 * open pending transaction updates in place once the response commits.
 * Stale background results are discarded by sequence number.
 */
internal class TransactionDetailsActivity : Activity() {

    // ------------------------------------------------------------------
    // In-process remembered tab (F036, upstream parity)
    // ------------------------------------------------------------------

    companion object {
        /** Intent extra carrying the transaction row ID (F047: by ID, not body). */
        const val EXTRA_TRANSACTION_ID = "dev.chuckest.transaction_id"

        private const val MISSING_ID = -1L
        private const val TAB_OVERVIEW = 0
        private const val TAB_REQUEST = 1
        private const val TAB_RESPONSE = 2
        private const val INVALIDATION_DEBOUNCE_MS = 200L

        /**
         * Last selected tab index, kept for the lifetime of the process.
         * Mirrors the upstream `TransactionActivity.selectedTabPosition`
         * companion-object static (F036: in-process static state, not a
         * persisted preference). No Activity reference is stored here.
         */
        @Volatile
        var lastSelectedTab: Int = TAB_OVERVIEW

        private const val REQUEST_SAVE_BODY = 1001
        private const val KEY_URL_ENCODED = "chuckest.details.url_encoded"
        private const val KEY_SELECTED_TAB = "chuckest.details.selected_tab"
    }

    // ------------------------------------------------------------------
    // Views
    // ------------------------------------------------------------------

    private lateinit var titleView: TextView
    private lateinit var urlToggleButton: Button

    private lateinit var tabOverview: Button
    private lateinit var tabRequest: Button
    private lateinit var tabResponse: Button

    private lateinit var overviewContainer: LinearLayout

    private lateinit var requestContainer: LinearLayout
    private lateinit var requestStatus: TextView
    private lateinit var requestPayload: ListView
    private lateinit var copyRequestHeaders: Button
    private lateinit var copyRequestRaw: Button
    private lateinit var copyRequestFormatted: Button

    private lateinit var responseContainer: LinearLayout
    private lateinit var responseStatus: TextView
    private lateinit var responsePayload: ListView
    private lateinit var copyResponseHeaders: Button
    private lateinit var copyResponseRaw: Button
    private lateinit var copyResponseFormatted: Button

    // Body search strip (F041/F042)
    private lateinit var requestSearchBar: View
    private lateinit var requestSearchInput: EditText
    private lateinit var requestSearchPrev: Button
    private lateinit var requestSearchNext: Button
    private lateinit var requestSearchCounter: TextView

    private lateinit var responseSearchBar: View
    private lateinit var responseSearchInput: EditText
    private lateinit var responseSearchPrev: Button
    private lateinit var responseSearchNext: Button
    private lateinit var responseSearchCounter: TextView

    // export actions
    private lateinit var shareLogBtn: Button
    private lateinit var shareCurlBtn: Button
    private lateinit var shareTxtBtn: Button
    private lateinit var shareHarBtn: Button
    private lateinit var saveRequestBodyBtn: Button
    private lateinit var saveResponseBodyBtn: Button
    private var pendingSaveSide: String? = null

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    private var currentTxnId: Long = MISSING_ID
    private var currentTransaction: Transaction? = null

    private var selectedTab: Int = TAB_OVERVIEW
    private var urlEncoded: Boolean = false  // false = decoded (default display)
    private var loadSequence: Int = 0
    private var pendingReload: Boolean = false
    private var hasLoaded: Boolean = false

    /**
     * Bumped every time the payload items are rebuilt (bindAll). Search
     * results started against an older item list are discarded.
     */
    private var payloadGeneration: Int = 0

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var requestAdapter: PayloadAdapter = PayloadAdapter()
    private var responseAdapter: PayloadAdapter = PayloadAdapter()

    /** Per-tab search state (F041: request/response searches never mix). */
    private class SearchState {
        var query: String = ""
        var matches: List<SearchMatch> = emptyList()
        var currentIndex: Int = -1
        var seq: Int = 0
    }

    private val requestSearch = SearchState()
    private val responseSearch = SearchState()

    private var searchBackgroundColor: Int = 0
    private var searchForegroundColor: Int = 0
    private var searchCurrentBackgroundColor: Int = 0

    /** Raw/formatted body text caches for copy actions (F040). */
    private var requestRawBody: String? = null
    private var requestFormattedBody: String? = null
    private var responseRawBody: String? = null
    private var responseFormattedBody: String? = null

    // ------------------------------------------------------------------
    // Capture invalidation listener (F035: pending → complete refresh)
    // ------------------------------------------------------------------

    private val coalesceReload = Runnable {
        pendingReload = false
        if (currentTxnId != MISSING_ID) loadTransaction(currentTxnId)
    }

    private val changeListener = object : TransactionListener {
        override fun onTransactionsChanged() {
            if (pendingReload) return
            pendingReload = true
            mainHandler.postDelayed(coalesceReload, INVALIDATION_DEBOUNCE_MS)
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.chuckest_activity_details)
        dev.chuckest.internal.support.EdgeToEdge.apply(this, findViewById(android.R.id.content))
        initViews()
        initTabListeners()
        initCopyButtonListeners()
        initSearchListeners()

        workerThread = HandlerThread("chuckest-details").also { it.start() }
        workerHandler = Handler(workerThread!!.looper)

        currentTxnId = intent.getLongExtra(EXTRA_TRANSACTION_ID, MISSING_ID)

        if (currentTxnId == MISSING_ID) {
            titleView.setText(R.string.chuckest_detail_missing_id)
            return
        }

        // F036/F046: restore URL mode and tab across recreation (the tab also
        // has the in-process remembered default).
        if (savedInstanceState != null) {
            urlEncoded = savedInstanceState.getBoolean(KEY_URL_ENCODED, false)
            selectedTab = savedInstanceState.getInt(KEY_SELECTED_TAB, lastSelectedTab)
        } else {
            selectedTab = lastSelectedTab
        }
        showTab(selectedTab)
        loadTransaction(currentTxnId)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_URL_ENCODED, urlEncoded)
        outState.putInt(KEY_SELECTED_TAB, selectedTab)
    }

    override fun onResume() {
        super.onResume()
        dev.chuckest.internal.notification.InspectorForeground.isInForeground = true
        // Subscribe only while the screen is active (ARCHITECTURE).
        dispatcher()?.addTransactionListener(changeListener)
    }

    override fun onPause() {
        super.onPause()
        dev.chuckest.internal.notification.InspectorForeground.isInForeground = false
        dispatcher()?.removeTransactionListener(changeListener)
        mainHandler.removeCallbacks(coalesceReload)
        pendingReload = false
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(coalesceReload)
        // F044: release the adapter-owned preview bitmaps on close.
        requestAdapter.releaseImages()
        responseAdapter.releaseImages()
        workerHandler?.removeCallbacksAndMessages(null)
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // View initialisation
    // ------------------------------------------------------------------

    private fun initViews() {
        titleView = findViewById(R.id.chuckest_detail_title)
        urlToggleButton = findViewById(R.id.chuckest_url_toggle)
        tabOverview = findViewById(R.id.chuckest_tab_overview)
        tabRequest = findViewById(R.id.chuckest_tab_request)
        tabResponse = findViewById(R.id.chuckest_tab_response)
        overviewContainer = findViewById(R.id.chuckest_overview_container)

        requestContainer = findViewById(R.id.chuckest_request_container)
        requestStatus = findViewById(R.id.chuckest_request_status)
        requestPayload = findViewById(R.id.chuckest_request_payload)
        copyRequestHeaders = findViewById(R.id.chuckest_copy_request_headers)
        copyRequestRaw = findViewById(R.id.chuckest_copy_request_raw)
        copyRequestFormatted = findViewById(R.id.chuckest_copy_request_formatted)

        responseContainer = findViewById(R.id.chuckest_response_container)
        responseStatus = findViewById(R.id.chuckest_response_status)
        responsePayload = findViewById(R.id.chuckest_response_payload)
        copyResponseHeaders = findViewById(R.id.chuckest_copy_response_headers)
        copyResponseRaw = findViewById(R.id.chuckest_copy_response_raw)
        copyResponseFormatted = findViewById(R.id.chuckest_copy_response_formatted)

        requestSearchBar = findViewById(R.id.chuckest_search_request_bar)
        requestSearchInput = findViewById(R.id.chuckest_search_request_input)
        requestSearchPrev = findViewById(R.id.chuckest_search_request_prev)
        requestSearchNext = findViewById(R.id.chuckest_search_request_next)
        requestSearchCounter = findViewById(R.id.chuckest_search_request_counter)

        responseSearchBar = findViewById(R.id.chuckest_search_response_bar)
        responseSearchInput = findViewById(R.id.chuckest_search_response_input)
        responseSearchPrev = findViewById(R.id.chuckest_search_response_prev)
        responseSearchNext = findViewById(R.id.chuckest_search_response_next)
        responseSearchCounter = findViewById(R.id.chuckest_search_response_counter)

        shareLogBtn = findViewById(R.id.chuckest_share_log)
        shareCurlBtn = findViewById(R.id.chuckest_share_curl)
        shareTxtBtn = findViewById(R.id.chuckest_share_txt)
        shareHarBtn = findViewById(R.id.chuckest_share_har)
        saveRequestBodyBtn = findViewById(R.id.chuckest_save_request_body)
        saveResponseBodyBtn = findViewById(R.id.chuckest_save_response_body)

        // Upstream highlight palette (Color.YELLOW / Color.RED / Color.GREEN).
        searchBackgroundColor = resources.getColor(R.color.chuckest_search_background)
        searchForegroundColor = resources.getColor(R.color.chuckest_search_foreground)
        searchCurrentBackgroundColor = resources.getColor(R.color.chuckest_search_current_background)

        requestPayload.adapter = requestAdapter
        responsePayload.adapter = responseAdapter
    }

    private fun initTabListeners() {
        tabOverview.setOnClickListener { selectTab(TAB_OVERVIEW) }
        tabRequest.setOnClickListener { selectTab(TAB_REQUEST) }
        tabResponse.setOnClickListener { selectTab(TAB_RESPONSE) }
    }

    private fun initCopyButtonListeners() {
        copyRequestHeaders.setOnClickListener {
            currentTransaction?.requestHeaders?.let { headers ->
                copyText(headersToString(headers), getString(R.string.chuckest_tab_request))
            }
        }
        copyRequestRaw.setOnClickListener {
            requestRawBody?.let { copyText(it, getString(R.string.chuckest_tab_request)) }
        }
        copyRequestFormatted.setOnClickListener {
            requestFormattedBody?.let { copyText(it, getString(R.string.chuckest_tab_request)) }
        }
        copyResponseHeaders.setOnClickListener {
            currentTransaction?.responseHeaders?.let { headers ->
                copyText(headersToString(headers), getString(R.string.chuckest_tab_response))
            }
        }
        copyResponseRaw.setOnClickListener {
            responseRawBody?.let { copyText(it, getString(R.string.chuckest_tab_response)) }
        }
        copyResponseFormatted.setOnClickListener {
            responseFormattedBody?.let { copyText(it, getString(R.string.chuckest_tab_response)) }
        }
    }

    // ------------------------------------------------------------------
    // Body search (F041/F042)
    // ------------------------------------------------------------------

    private fun initSearchListeners() {
        requestSearchInput.addTextChangedListener(searchWatcher(requestSearch, requestAdapter, requestSearchCounter, requestSearchPrev, requestSearchNext, requestPayload))
        responseSearchInput.addTextChangedListener(searchWatcher(responseSearch, responseAdapter, responseSearchCounter, responseSearchPrev, responseSearchNext, responsePayload))

        shareLogBtn.setOnClickListener {
            currentTransaction?.let { txn ->
                startActivity(
                    ExportShare.shareAsText(
                        this,
                        getString(R.string.chuckest_share_title),
                        "Chuckest transaction",
                        LogExporter.formatSingle(txn),
                    ),
                )
            }
        }
        shareCurlBtn.setOnClickListener {
            currentTransaction?.let { txn ->
                startActivity(
                    ExportShare.shareAsText(
                        this,
                        getString(R.string.chuckest_share_title),
                        "cURL command",
                        CurlExporter.toCurl(txn),
                    ),
                )
            }
        }
        shareTxtBtn.setOnClickListener { currentTransaction?.let { shareAsFile(LogExporter.formatSingle(it), "transaction", "txt") } }
        shareHarBtn.setOnClickListener {
            currentTransaction?.let { txn ->
                shareAsFile(
                    HarExporter.harJson(listOf(txn), "Chuckest", EXPORT_CREATOR_VERSION),
                    "transaction",
                    "har",
                )
            }
        }
        saveRequestBodyBtn.setOnClickListener { pendingSaveSide = "request"; openSaveBody() }
        saveResponseBodyBtn.setOnClickListener { pendingSaveSide = "response"; openSaveBody() }

        requestSearchPrev.setOnClickListener {
            onSearchNav(requestSearch, requestAdapter, requestPayload, requestSearchCounter, forward = false)
        }
        requestSearchNext.setOnClickListener {
            onSearchNav(requestSearch, requestAdapter, requestPayload, requestSearchCounter, forward = true)
        }
        responseSearchPrev.setOnClickListener {
            onSearchNav(responseSearch, responseAdapter, responsePayload, responseSearchCounter, forward = false)
        }
        responseSearchNext.setOnClickListener {
            onSearchNav(responseSearch, responseAdapter, responsePayload, responseSearchCounter, forward = true)
        }
    }

    private fun searchWatcher(
        state: SearchState,
        adapter: PayloadAdapter,
        counter: TextView,
        prev: Button,
        next: Button,
        list: ListView,
    ): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            onQueryChanged(state, adapter, counter, prev, next, list, s?.toString().orEmpty())
        }
    }

    /**
     * F041: query change re-indexes matches off the main thread and applies
     * only the freshest result (query sequence + payload generation guards).
     */
    private fun onQueryChanged(
        state: SearchState,
        adapter: PayloadAdapter,
        counter: TextView,
        prev: Button,
        next: Button,
        list: ListView,
        query: String,
    ) {
        state.query = query
        val mySeq = ++state.seq
        val gen = payloadGeneration

        if (query.isBlank() || query.length < BodySearchIndex.MIN_QUERY_LENGTH) {
            adapter.clearSearchState()
            state.matches = emptyList()
            state.currentIndex = -1
            counter.visibility = View.GONE
            prev.isEnabled = false
            next.isEnabled = false
            return
        }

        // A pending query must not show the previous query's highlights or navigation.
        adapter.clearSearchState()
        state.matches = emptyList()
        state.currentIndex = -1
        // While computing, hide the stale counter.
        counter.visibility = View.GONE
        prev.isEnabled = false
        next.isEnabled = false

        val lines = adapter.bodyLineTexts()
        if (lines.isEmpty()) return
        val handler = workerHandler ?: return
        handler.post {
            val matches = BodySearchIndex.find(query, lines)
            mainHandler.post {
                if (mySeq != state.seq || gen != payloadGeneration || isFinishing || isDestroyed) {
                    return@post
                }
                applySearchResult(state, adapter, counter, prev, next, list, matches, query)
            }
        }
    }

    private fun applySearchResult(
        state: SearchState,
        adapter: PayloadAdapter,
        counter: TextView,
        prev: Button,
        next: Button,
        list: ListView,
        matches: List<SearchMatch>,
        query: String,
    ) {
        state.matches = matches
        if (matches.isEmpty()) {
            adapter.clearSearchState()
            state.currentIndex = -1
            counter.visibility = View.GONE
            prev.isEnabled = false
            next.isEnabled = false
            return
        }
        state.currentIndex = 0
        adapter.applySearchState(
            matches = matches,
            currentIndex = 0,
            queryLength = query.length,
            backgroundColor = searchBackgroundColor,
            foregroundColor = searchForegroundColor,
            currentBackgroundColor = searchCurrentBackgroundColor,
        )
        counter.text = getString(R.string.chuckest_search_counter_format, 1, matches.size)
        counter.visibility = View.VISIBLE
        prev.isEnabled = true
        next.isEnabled = true
        // Auto-scroll to the first match (upstream delays 600 ms; here we
        // scroll as soon as the result lands — deterministic for tests).
        list.setSelection(matches[0].lineIndex)
    }

    /**
     * F042: previous/next move cyclically through the matches; the active
     * match is repainted with the distinct background and the counter updates.
     */
    private fun onSearchNav(
        state: SearchState,
        adapter: PayloadAdapter,
        list: ListView,
        counter: TextView,
        forward: Boolean,
    ) {
        val matches = state.matches
        if (matches.isEmpty()) return
        val idx = BodySearchIndex.nextIndex(state.currentIndex, matches.size, forward)
        state.currentIndex = idx
        adapter.applySearchState(
            matches = matches,
            currentIndex = idx,
            queryLength = state.query.length,
            backgroundColor = searchBackgroundColor,
            foregroundColor = searchForegroundColor,
            currentBackgroundColor = searchCurrentBackgroundColor,
        )
        counter.text = getString(R.string.chuckest_search_counter_format, idx + 1, matches.size)
        list.setSelection(matches[idx].lineIndex)
    }

    // ------------------------------------------------------------------
    // Tab switching (F035, F036)
    // ------------------------------------------------------------------

    private fun selectTab(tab: Int) {
        selectedTab = tab
        lastSelectedTab = tab  // F036: in-process remembered tab
        showTab(tab)
    }

    private fun showTab(tab: Int) {
        tabOverview.alpha = if (tab == TAB_OVERVIEW) 1f else 0.5f
        tabRequest.alpha = if (tab == TAB_REQUEST) 1f else 0.5f
        tabResponse.alpha = if (tab == TAB_RESPONSE) 1f else 0.5f

        when (tab) {
            TAB_OVERVIEW -> {
                overviewContainer.visibility = View.VISIBLE
                requestContainer.visibility = View.GONE
                responseContainer.visibility = View.GONE
            }
            TAB_REQUEST -> {
                overviewContainer.visibility = View.GONE
                requestContainer.visibility = View.VISIBLE
                responseContainer.visibility = View.GONE
            }
            TAB_RESPONSE -> {
                overviewContainer.visibility = View.GONE
                requestContainer.visibility = View.GONE
                responseContainer.visibility = View.VISIBLE
            }
        }
    }

    // ------------------------------------------------------------------
    // Transaction loading (F047: by ID; stale-result discard)
    // ------------------------------------------------------------------

    private fun loadTransaction(id: Long) {
        val seq = ++loadSequence
        val mode = urlEncoded
        if (!hasLoaded) {
            titleView.setText(R.string.chuckest_loading)
        }
        val handler = workerHandler ?: return
        handler.post {
            // Store acquisition and formatting are both contained and off the main thread.
            var loadFailed = false
            val prepared = try {
                TransactionStore(applicationContext).use { it.getById(id) }?.let { txn ->
                    Triple(txn,
                        buildFormattedBody(txn.requestBody, txn.requestContentType, txn.isRequestBodyEncoded, mode),
                        buildFormattedBody(txn.responseBody, txn.responseContentType, txn.isResponseBodyEncoded, mode))
                }
            } catch (_: Exception) { loadFailed = true; null }
            mainHandler.post {
                // Stale-result discard: if the activity is finishing or the
                // sequence has moved on (e.g. a newer load was triggered),
                // drop this result.
                if (seq != loadSequence || mode != urlEncoded || isFinishing || isDestroyed) return@post
                hasLoaded = true
                val txn = prepared?.first
                if (txn == null) {
                    titleView.setText(if (loadFailed) R.string.chuckest_list_error else R.string.chuckest_detail_not_found)
                    return@post
                }
                currentTransaction = txn
                requestFormattedBody = prepared.second
                responseFormattedBody = prepared.third
                bindAll(txn)
            }
        }
    }

    private fun bindAll(txn: Transaction) {
        // Title: "METHOD pathWithQuery" using the current URL mode (F037).
        val pathWithQuery = FormattedUrl.from(txn.url, urlEncoded)?.pathWithQuery
            ?: txn.path.orEmpty()
        titleView.text = "${txn.method ?: "?"} $pathWithQuery"

        // export actions need a loaded transaction.
        shareLogBtn.isEnabled = true
        shareCurlBtn.isEnabled = true
        shareTxtBtn.isEnabled = true
        shareHarBtn.isEnabled = true
        saveRequestBodyBtn.isEnabled = !txn.requestBody.isNullOrEmpty()
        saveResponseBodyBtn.isEnabled = !txn.responseBody.isNullOrEmpty()

        // URL toggle (F037): visible only when the two forms differ.
        if (FormattedUrl.doesUrlRequireEncoding(txn.url)) {
            urlToggleButton.visibility = View.VISIBLE
            urlToggleButton.text =
                if (urlEncoded) getString(R.string.chuckest_url_decoded)
                else getString(R.string.chuckest_url_encoded)
            urlToggleButton.setOnClickListener { toggleUrlMode() }
        } else {
            urlToggleButton.visibility = View.GONE
        }

        buildOverview(txn)
        // Payload items are rebuilt -> stale search results no longer apply.
        payloadGeneration++
        buildRequestPayload(txn)
        buildResponsePayload(txn)
        restoreSearch(requestSearch, requestAdapter, requestSearchCounter, requestSearchPrev, requestSearchNext, requestPayload, requestSearchBar, requestSearchInput)
        restoreSearch(responseSearch, responseAdapter, responseSearchCounter, responseSearchPrev, responseSearchNext, responsePayload, responseSearchBar, responseSearchInput)
    }

    /**
     * Shows/hides the search strip for a tab and re-runs the current query
     * after a payload rebuild (F041: search survives in-place refresh).
     */
    private fun restoreSearch(
        state: SearchState,
        adapter: PayloadAdapter,
        counter: TextView,
        prev: Button,
        next: Button,
        list: ListView,
        bar: View,
        input: EditText,
    ) {
        if (!adapter.hasBodyLines()) {
            bar.visibility = View.GONE
            adapter.clearSearchState()
            state.matches = emptyList()
            state.currentIndex = -1
            counter.visibility = View.GONE
            prev.isEnabled = false
            next.isEnabled = false
            return
        }
        bar.visibility = View.VISIBLE
        state.query = input.text.toString()
        if (state.query.isNotBlank()) {
            // Re-run the current query against the fresh items.
            onQueryChanged(state, adapter, counter, prev, next, list, state.query)
        } else {
            counter.visibility = View.GONE
            prev.isEnabled = false
            next.isEnabled = false
        }
    }

    private fun toggleUrlMode() {
        urlEncoded = !urlEncoded
        if (currentTransaction != null) loadTransaction(currentTxnId)
    }

    // ------------------------------------------------------------------
    // Overview tab (F035)
    // ------------------------------------------------------------------

    private fun buildOverview(txn: Transaction) {
        overviewContainer.removeAllViews()

        // URL (F037: respect the chosen mode)
        val urlDisplay = FormattedUrl.from(txn.url, urlEncoded)?.url
            ?: txn.url ?: "—"
        addOverviewRow(R.id.chuckest_ov_url, "URL", urlDisplay)

        // Host IP (F035: peer IP if present)
        if (!txn.hostIp.isNullOrEmpty()) {
            addOverviewRow(R.id.chuckest_ov_host_ip, "Host IP", txn.hostIp)
        }

        // Method
        addOverviewRow(R.id.chuckest_ov_method, "Method", txn.method ?: "—")

        // Protocol
        addOverviewRow(R.id.chuckest_ov_protocol, "Protocol", txn.protocol ?: "—")

        // Status (F035: active / error / empty states)
        val statusText = when {
            txn.error != null -> "Failed: ${txn.error}"
            txn.responseCode == null -> "Pending"
            else -> "${txn.responseCode} ${txn.responseMessage.orEmpty()}".trim()
        }
        addOverviewRow(R.id.chuckest_ov_status, "Status", statusText)

        // SSL
        val sslValue = if (txn.isSsl) "Yes" else "No"
        addOverviewRow(R.id.chuckest_ov_ssl, "SSL", sslValue)

        // TLS version (F035: TLS)
        if (!txn.responseTlsVersion.isNullOrEmpty()) {
            addOverviewRow(R.id.chuckest_ov_tls, "TLS", txn.responseTlsVersion)
        }

        // Cipher suite
        if (!txn.responseCipherSuite.isNullOrEmpty()) {
            addOverviewRow(R.id.chuckest_ov_cipher, "Cipher", txn.responseCipherSuite)
        }

        // Request time
        if (txn.requestDate != null) {
            addOverviewRow(R.id.chuckest_ov_request_time, "Request time", formatTimestamp(txn.requestDate))
        }

        // Response time
        if (txn.responseDate != null) {
            addOverviewRow(R.id.chuckest_ov_response_time, "Response time", formatTimestamp(txn.responseDate))
        }

        // Duration
        if (txn.tookMs != null) {
            addOverviewRow(R.id.chuckest_ov_duration, "Duration", "${txn.tookMs} ms")
        }

        // Request size
        addOverviewRow(R.id.chuckest_ov_request_size, "Request size", formatBytes(txn.requestPayloadSize ?: 0L))

        // Response size
        addOverviewRow(R.id.chuckest_ov_response_size, "Response size", formatBytes(txn.responsePayloadSize ?: 0L))

        // Total size
        val totalSize = (txn.requestPayloadSize ?: 0L) + (txn.responsePayloadSize ?: 0L)
        addOverviewRow(R.id.chuckest_ov_total_size, "Total size", formatBytes(totalSize))

        // GraphQL operation (if detected)
        if (txn.graphQlDetected) {
            addOverviewRow(R.id.chuckest_ov_graphql, "GraphQL", txn.graphQlOperationName ?: "unnamed operation")
        }

        // Error (if failed)
        if (txn.error != null) {
            addOverviewRow(R.id.chuckest_ov_error, "Error", txn.error)
        }
    }

    /**
     * Adds a "label: value" overview row with a stable [valueId] on the value
     * view (stage: stable IDs for subsequent UI tests).
     */
    private fun addOverviewRow(valueId: Int, label: String, value: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val labelView = TextView(this).apply {
            text = label
            textSize = 13f
            setPadding(0, 0, dp(12), 0)
        }
        val valueView = TextView(this).apply {
            id = valueId
            text = value
            textSize = 13f
            setTextIsSelectable(true)
        }
        row.addView(labelView)
        row.addView(
            valueView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        overviewContainer.addView(row)
    }

    private fun formatTimestamp(millis: Long): String =
        DateFormat.getDateTimeInstance().format(Date(millis))

    // ------------------------------------------------------------------
    // Request payload tab (F035, F040, F043)
    // ------------------------------------------------------------------

    private fun buildRequestPayload(txn: Transaction) {
        val items = mutableListOf<PayloadItem>()

        // Headers (F035, F040: selectable text)
        if (!txn.requestHeaders.isNullOrEmpty()) {
            items.add(PayloadItem.HeaderItem(buildHeadersSpanned(txn.requestHeaders)))
        }

        // Body
        requestRawBody = txn.requestBody


        val bodyText = requestFormattedBody
        if (bodyText.isNullOrEmpty()) {
            if (txn.isRequestBodyEncoded) {
                items.add(PayloadItem.StatusItem(getString(R.string.chuckest_body_omitted)))
            } else {
                items.add(PayloadItem.StatusItem(getString(R.string.chuckest_body_empty)))
            }
        } else {
            val spanned = buildBodySpanned(bodyText, txn.requestContentType)
            val lines = spannedDisplayLines(spanned)
            lines.forEach { items.add(PayloadItem.BodyLineItem(it)) }
        }

        requestAdapter.setItems(items)
        // Show/hide copy buttons based on availability
        copyRequestHeaders.isEnabled = !txn.requestHeaders.isNullOrEmpty()
        copyRequestRaw.isEnabled = !requestRawBody.isNullOrEmpty()
        copyRequestFormatted.isEnabled = !requestFormattedBody.isNullOrEmpty()

        // Status text (for pending / failed / empty states)
        when {
            txn.error != null -> {
                requestStatus.text = getString(R.string.chuckest_response_failed)
                requestStatus.visibility = View.VISIBLE
            }
            else -> {
                requestStatus.visibility = View.GONE
            }
        }
    }

    // ------------------------------------------------------------------
    // Response payload tab (F035, F040, F043)
    // ------------------------------------------------------------------

    private fun buildResponsePayload(txn: Transaction) {
        val items = mutableListOf<PayloadItem>()

        // If the transaction is still pending, show a status message.
        if (txn.responseCode == null && txn.error == null) {
            items.add(PayloadItem.StatusItem(getString(R.string.chuckest_response_pending)))
            responseAdapter.setItems(items)
            copyResponseHeaders.isEnabled = false
            copyResponseRaw.isEnabled = false
            copyResponseFormatted.isEnabled = false
            responseStatus.visibility = View.GONE
            return
        }

        // If the transaction failed, show the error.
        if (txn.error != null) {
            items.add(PayloadItem.StatusItem(getString(R.string.chuckest_response_failed)))
            responseAdapter.setItems(items)
            copyResponseHeaders.isEnabled = false
            copyResponseRaw.isEnabled = false
            copyResponseFormatted.isEnabled = false
            return
        }

        // Headers
        if (!txn.responseHeaders.isNullOrEmpty()) {
            items.add(PayloadItem.HeaderItem(buildHeadersSpanned(txn.responseHeaders)))
        }

        // Image (F035/F044): decoded off the main thread; a loading row is
        // placed now and swapped when the bounded decode lands.
        val imageData = txn.responseImageData
        if (imageData != null && imageData.isNotEmpty()) {
            items.add(PayloadItem.StatusItem(getString(R.string.chuckest_image_loading)))
            val slot = items.size - 1
            decodeImage(responseAdapter, slot, imageData)
        }

        // Body
        responseRawBody = txn.responseBody


        val bodyText = responseFormattedBody
        if (bodyText.isNullOrEmpty()) {
            if (txn.isResponseBodyEncoded && (imageData == null || imageData.isEmpty())) {
                items.add(PayloadItem.StatusItem(getString(R.string.chuckest_body_omitted)))
            } else if (imageData == null || imageData.isEmpty()) {
                items.add(PayloadItem.StatusItem(getString(R.string.chuckest_body_empty)))
            }
        } else {
            val spanned = buildBodySpanned(bodyText, txn.responseContentType)
            val lines = spannedDisplayLines(spanned)
            lines.forEach { items.add(PayloadItem.BodyLineItem(it)) }
        }

        responseAdapter.setItems(items)
        copyResponseHeaders.isEnabled = !txn.responseHeaders.isNullOrEmpty()
        copyResponseRaw.isEnabled = !responseRawBody.isNullOrEmpty()
        copyResponseFormatted.isEnabled = !responseFormattedBody.isNullOrEmpty()

        responseStatus.visibility = View.GONE
    }

    // ------------------------------------------------------------------
    // Image decode (F044/F045: background decode, bounded, stale-discarded)
    // ------------------------------------------------------------------

    /**
     * Decodes the stored image bytes on the worker thread and swaps the
     * loading row at [slot] for the decoded preview (or a failure state).
     * Results from an older payload rebuild are discarded and the bitmap is
     * recycled.
     */
    private fun decodeImage(adapter: PayloadAdapter, slot: Int, bytes: ByteArray) {
        val gen = payloadGeneration
        val handler = workerHandler ?: return
        handler.post {
            val preview = ImagePreviewDecoder.decode(bytes)
            mainHandler.post {
                if (gen != payloadGeneration || isFinishing || isDestroyed) {
                    preview?.bitmap?.recycle()
                    return@post
                }
                if (preview == null) {
                    adapter.replaceWithStatus(slot, getString(R.string.chuckest_image_failed))
                } else {
                    adapter.replaceWithImage(slot, preview.bitmap, preview.luminance)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Body formatting (F037: mode-consistent form body; F038/F039: JSON/XML)
    // ------------------------------------------------------------------

    /**
     * Builds the formatted body text (plain String, no spans).
     *
     * - JSON → pretty-printed (F038)
     * - XML → indented (F039)
     * - form-urlencoded → decoded key:value lines only in decoded URL mode
     * (F037: "form body formatting узгоджується з mode"); in encoded mode
     * the raw encoded string is returned.
     * - other / encoded → raw text unchanged.
     */
    private fun buildFormattedBody(
        raw: String?,
        contentType: String?,
        encoded: Boolean,
        urlMode: Boolean = urlEncoded,
    ): String? {
        if (raw.isNullOrEmpty()) return raw
        if (encoded) return raw  // binary/encoded: no formatting
        return when (BodyFormatter.mediaType(contentType)) {
            "json" -> BodyFormatter.formatJson(raw)
            "xml" -> BodyFormatter.formatXml(raw)
            "form" -> if (urlMode) raw else BodyFormatter.formatUrlEncodedForm(raw)
            else -> raw
        }
    }

    /**
     * Builds the spanned display version of the formatted body.
     *
     * For JSON content, [JsonHighlighter.spanJson] applies color spans to the
     * pretty-printed text. For other types the plain formatted text is used.
     * Spans never alter the underlying text (F038/F040).
     */
    private fun buildBodySpanned(
        formattedBody: String,
        contentType: String?,
    ): android.text.SpannableStringBuilder {
        return when (BodyFormatter.mediaType(contentType)) {
            "json" -> JsonHighlighter.spanJson(formattedBody)
            else -> android.text.SpannableStringBuilder(formattedBody)
        }
    }

    /**
     * Builds a [android.text.SpannableStringBuilder] with all headers as
     * "Name: Value" lines, header names in bold.
     */
    private fun buildHeadersSpanned(
        headers: List<Pair<String, String>>,
    ): android.text.SpannableStringBuilder {
        val sb = android.text.SpannableStringBuilder()
        headers.forEachIndexed { index, (name, value) ->
            if (index > 0) sb.append('\n')
            val nameStart = sb.length
            sb.append(name)
            sb.append(": ")
            sb.append(value)
            // Bold the header name.
            sb.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                nameStart, nameStart + name.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return sb
    }

    /** Plain-text headers for the clipboard (F040: no markup spans). */
    private fun headersToString(headers: List<Pair<String, String>>): String =
        headers.joinToString("\n") { "${it.first}: ${it.second}" }

    // ------------------------------------------------------------------
    // Clipboard (F040)
    // ------------------------------------------------------------------

    private fun copyText(text: String, label: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, getString(R.string.chuckest_copied_to_clipboard), Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------
    // Utilities
    // ------------------------------------------------------------------

    /**
     * Resolves the registered collector's dispatcher without letting a
     * failing dispatcher/DB creation crash the screen (best-effort).
     */
    private fun dispatcher(): CollectorDispatcher? =
        ChuckestRuntime.collector?.let { c -> runCatching { c.dispatcher }.getOrNull() }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------
    // file sharing + SAF document save
    // ------------------------------------------------------------------

    private fun shareAsFile(content: String, baseName: String, extension: String) {
        workerHandler?.post {
            val file = ExportFiles.writeExport(applicationContext, content, baseName, extension)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                val intent = file?.let { ExportShare.shareAsFile(this, it, getString(R.string.chuckest_share_title), "Chuckest export", baseName) }
                try {
                    if (intent != null) startActivity(intent)
                    else Toast.makeText(this, R.string.chuckest_export_no_file, Toast.LENGTH_SHORT).show()
                } catch (_: Exception) { Toast.makeText(this, R.string.chuckest_export_no_file, Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun openSaveBody() {
        val name = if (pendingSaveSide == "request") "chuckest-request.txt" else "chuckest-response.txt"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        try {
            startActivityForResult(intent, REQUEST_SAVE_BODY)
        } catch (t: Throwable) {
            Toast.makeText(this, getString(R.string.chuckest_save_failed), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SAVE_BODY || resultCode != RESULT_OK) return
        val uri = data?.data
        if (uri == null) {
            Toast.makeText(this, getString(R.string.chuckest_save_failed), Toast.LENGTH_SHORT).show()
            return
        }
        val text =
            when (pendingSaveSide) {
                "request" -> currentTransaction?.requestBody
                else -> currentTransaction?.responseBody
            } ?: ""
        workerHandler?.post {
            val ok = try {
                val file = ExportFiles.writeExport(applicationContext, text, "saved_body", "txt") ?: error("Export budget exceeded")
                val stream = contentResolver.openOutputStream(uri) ?: error("No output stream")
                stream.use { out -> file.inputStream().use { it.copyTo(out, 8192) } }
                true
            } catch (_: Exception) { false }
            mainHandler.post {
                if (!isFinishing && !isDestroyed) Toast.makeText(this,
                    if (ok) R.string.chuckest_file_saved else R.string.chuckest_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

}
