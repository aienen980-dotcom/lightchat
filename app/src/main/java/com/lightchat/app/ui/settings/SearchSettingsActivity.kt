package com.lightchat.app.ui.settings

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.SearchSettingsRepository
import com.lightchat.app.model.AggregateOptions
import com.lightchat.app.model.SearchChannel
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.model.SearchSettingsDraft
import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.network.search.TurnSearchPolicy
import com.lightchat.app.network.search.SearchEndpoint
import com.lightchat.app.network.search.SearchPrompt
import com.lightchat.app.network.search.UserPage
import com.lightchat.app.network.search.SearchFilters
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.ui.chat.SearchTurnDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.lightchat.app.ui.PressAlertDialogBuilder

/**
 * Web search settings: provider, endpoint, API key (write-only, never read back), and
 * the insecure-HTTP opt-in. The stored key is only described by state; the key field
 * starts empty. A blank field keeps a saved key only for the same adapter and
 * endpoint origin; other destinations need a new credential.
 */
class SearchSettingsActivity : AppCompatActivity() {

    private lateinit var root: View
    private lateinit var adapterRow: View
    private lateinit var adapterValue: TextView
    private lateinit var endpointInput: EditText
    private lateinit var resultsInput: EditText
    private lateinit var timeoutInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var keyState: TextView
    private lateinit var allowHttpCheck: CheckBox
    private lateinit var errorText: TextView
    private lateinit var saveButton: Button
    private lateinit var clearKeyButton: Button
    private lateinit var pages: CheckBox
    private lateinit var bing: CheckBox
    private lateinit var searx: EditText
    private lateinit var freeInfo: TextView
    private lateinit var previewButton: Button

    private val container by lazy { (application as LightChatApp).container }
    private val repo get() = container.searchSettings

    private var settings: SearchSettings? = null
    private var selectedAdapter: SearchAdapter = SearchAdapter.TAVILY
    private var loaded = false
    private var loadFailed = false
    private var loading = false
    private var saving = false
    private var clearingKey = false

    private val hasStoredKey: Boolean
        get() = settings?.let { it.hasApiKey || it.apiKeyUnreadable } ?: false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only API 30+ gets explicit edge-to-edge handling. On API 29 the system
        // decor fits the window and the manifest's adjustResize handles the IME.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        setContentView(R.layout.activity_search_settings)

        bindViews()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) applyInsets()

        adapterValue.text = providerName(selectedAdapter)
        setupListeners()
        updateUiEnabled()
        loadSettings()
    }

    private fun bindViews() {
        root = findViewById(R.id.searchSettingsRoot)
        adapterRow = findViewById(R.id.searchAdapterRow)
        adapterValue = findViewById(R.id.searchAdapterValue)
        endpointInput = findViewById(R.id.searchEndpointInput)
        resultsInput = findViewById(R.id.searchResultsInput)
        timeoutInput = findViewById(R.id.searchTimeoutInput)
        keyInput = findViewById(R.id.searchKeyInput)
        keyState = findViewById(R.id.searchKeyState)
        allowHttpCheck = findViewById(R.id.searchAllowHttp)
        errorText = findViewById(R.id.searchError)
        saveButton = findViewById(R.id.searchSaveButton)
        clearKeyButton = findViewById(R.id.searchClearKeyButton)
        pages = findViewById(R.id.aggregatePages)
        bing = findViewById(R.id.aggregateBing)
        searx = findViewById(R.id.aggregateSearx)
        freeInfo = findViewById(R.id.searchFreeInfo)
        previewButton = findViewById(R.id.searchPreviewButton)
    }

    private fun applyInsets() {
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = initialLeft + bars.left,
                top = initialTop + bars.top,
                right = initialRight + bars.right,
                bottom = initialBottom + maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.searchSettingsBack).setOnClickListener { finish() }
        adapterRow.setOnClickListener { showAdapterPicker() }
        saveButton.setOnClickListener { onSaveClicked() }
        findViewById<Button>(R.id.searchQuickThirty).setOnClickListener {
            resultsInput.setText(selectedAdapter.resultLimit.toString())
            clearError()
        }
        previewButton.setOnClickListener { previewSearch() }
        clearKeyButton.setOnClickListener { confirmClearKey() }
        endpointInput.doAfterTextChanged { updateKeyState() }
        allowHttpCheck.setOnCheckedChangeListener { _, _ -> updateKeyState() }
    }

    // ---- Loading ----

    private fun loadSettings() {
        loading = true
        loadFailed = false
        updateUiEnabled()
        lifecycleScope.launch {
            val loadedSettings = try {
                repo.load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (isFinishing || isDestroyed) return@launch
            loading = false
            if (loadedSettings == null) {
                loadFailed = true
                saveButton.setText(R.string.settings_search_retry)
                showError(getString(R.string.settings_search_load_failed))
                updateUiEnabled()
                return@launch
            }
            settings = loadedSettings
            bindProvider(loadedSettings.adapter)
            timeoutInput.setText(loadedSettings.timeoutSeconds.toString())
            loaded = true
            saveButton.setText(R.string.settings_search_save)
            updateKeyState()
            updateUiEnabled()
        }
    }

    // ---- Provider ----

    private fun providerName(adapter: SearchAdapter): String = when (adapter) {
        SearchAdapter.AGGREGATE -> getString(R.string.settings_search_aggregate)
        SearchAdapter.FREE -> getString(R.string.settings_search_free)
        SearchAdapter.MWMBL -> getString(R.string.settings_search_mwmbl)
        else -> adapter.label
    }

    private fun showAdapterPicker() {
        if (!loaded || saving || clearingKey) return
        val adapters = SearchAdapter.entries.toList()
        val labels = adapters.map(::providerName).toTypedArray()
        val checked = adapters.indexOf(selectedAdapter).coerceAtLeast(0)
        PressAlertDialogBuilder(this)
            .setTitle(R.string.settings_search_section_provider)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                adapters.getOrNull(which)?.let { applyAdapter(it) }
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    private fun applyAdapter(newAdapter: SearchAdapter) {
        if (newAdapter == selectedAdapter) return
        bindProvider(newAdapter)
        clearError()
        updateKeyState()
        updateUiEnabled()
    }

    /** Only restore the selected provider's own saved URL and HTTP consent. */
    private fun bindProvider(newAdapter: SearchAdapter) {
        selectedAdapter = newAdapter
        adapterValue.text = providerName(newAdapter)
        val saved = settings?.takeIf { it.adapter == newAdapter }
        val options = saved?.aggregate ?: AggregateOptions()
        pages.isChecked = options.pages
        bing.isChecked = options.bing
        searx.setText(options.searx.orEmpty())
        if (newAdapter == SearchAdapter.AGGREGATE && saved == null) {
            resultsInput.setText(newAdapter.resultLimit.toString())
        } else if (saved != null || (resultsInput.text.toString().toIntOrNull() ?: 0) > newAdapter.resultLimit) {
            resultsInput.setText((saved?.maxResults ?: 5).toString())
        }
        keyInput.setText("")
        // Never echo a legacy credential-bearing URL or silently redirect it
        // to a default provider. A replacement requires an explicit save.
        val blocked = saved?.let { SearchEndpoint.hasCredentials(it.endpoint) } == true
        allowHttpCheck.isChecked = !newAdapter.fixedAnonymous && !blocked && saved?.allowInsecureHttp == true
        endpointInput.setText(when {
            newAdapter.fixedAnonymous -> newAdapter.defaultEndpoint
            blocked -> ""
            else -> saved?.endpoint ?: newAdapter.defaultEndpoint
        })
    }

    // ---- Key state ----

    /** A stored credential only applies to the same adapter and normalized origin. */
    private fun matchesStoredOrigin(current: SearchSettings): Boolean =
        current.adapter == selectedAdapter && SearchEndpoint.sameOrigin(
            current.endpoint,
            current.allowInsecureHttp,
            endpointInput.text?.toString().orEmpty(),
            allowHttpCheck.isChecked,
        )

    private fun updateKeyState() {
        val current = settings
        val matchesOrigin = current?.let(::matchesStoredOrigin) == true
        val unreadable = current?.apiKeyUnreadable == true || (current?.hasApiKey == true && !matchesOrigin)
        val usableStored = matchesOrigin && current.hasApiKey && !unreadable
        val blocked = current?.adapter == selectedAdapter && !current.endpointValid &&
            endpointInput.text.isNullOrBlank() && SearchEndpoint.hasCredentials(current.endpoint)

        keyInput.hint = getString(
            when {
                usableStored -> R.string.settings_search_key_hint_saved
                selectedAdapter.requiresKey -> R.string.settings_search_key_hint_missing
                else -> R.string.settings_search_key_hint
            },
        )

        val stateText: String? = when {
            blocked -> getString(R.string.settings_search_endpoint_blocked)
            selectedAdapter.fixedAnonymous && hasStoredKey -> getString(R.string.settings_search_free_key_warning)
            unreadable -> getString(R.string.settings_search_key_unreadable)
            usableStored -> getString(R.string.settings_search_key_stored)
            selectedAdapter.requiresKey -> getString(
                R.string.settings_search_key_required,
                selectedAdapter.label,
            )
            else -> null
        }
        keyState.text = stateText.orEmpty()
        keyState.visibility = if (stateText == null) View.GONE else View.VISIBLE
        val warning = blocked || unreadable || (selectedAdapter.requiresKey && !usableStored)
        keyState.setTextColor(
            ContextCompat.getColor(this, if (warning) R.color.lc_danger else R.color.lc_text_secondary),
        )
    }

    private fun updateUiEnabled() {
        val ready = loaded && !saving && !clearingKey && !loading
        adapterRow.isEnabled = ready
        adapterRow.isClickable = ready
        adapterValue.isEnabled = ready
        val free = selectedAdapter.fixedAnonymous
        val fields = if (free) View.GONE else View.VISIBLE
        for (id in listOf(R.id.searchEndpointLabel, R.id.searchEndpointInput, R.id.searchKeyLabel,
                R.id.searchKeyInput, R.id.searchAllowHttp, R.id.searchHttpNote, R.id.searchClearKeyButton)) {
            findViewById<View>(id).visibility = fields
        }
        freeInfo.visibility = if (free) View.VISIBLE else View.GONE
        val aggregate = selectedAdapter == SearchAdapter.AGGREGATE
        findViewById<View>(R.id.aggregateOptions).visibility = if (aggregate) View.VISIBLE else View.GONE
        pages.isEnabled = ready && aggregate
        bing.isEnabled = ready && aggregate
        searx.isEnabled = ready && aggregate
        freeInfo.setText(when (selectedAdapter) {
            SearchAdapter.AGGREGATE -> R.string.aggregate_info
            SearchAdapter.FREE -> R.string.settings_search_free_info
            else -> R.string.settings_search_mwmbl_info
        })
        val wide = selectedAdapter.resultLimit > SearchSettingsRepository.MAX_RESULTS
        findViewById<Button>(R.id.searchQuickThirty).apply {
            visibility = if (wide) View.VISIBLE else View.GONE
            isEnabled = ready && wide
        }
        resultsInput.setHint(if (wide) R.string.settings_search_results_wide else R.string.settings_search_results_hint)
        val preview = free || canPreviewSaved()
        previewButton.visibility = if (preview) View.VISIBLE else View.GONE
        previewButton.isEnabled = preview && ready
        endpointInput.isEnabled = ready && !free
        resultsInput.isEnabled = ready
        timeoutInput.isEnabled = ready
        keyInput.isEnabled = ready && !free
        allowHttpCheck.isEnabled = ready && !free
        saveButton.isEnabled = ready || loadFailed
        clearKeyButton.isEnabled = ready && hasStoredKey
        adapterRow.alpha = if (ready) 1f else DISABLED_ALPHA
        saveButton.alpha = if (ready) 1f else DISABLED_ALPHA
        clearKeyButton.alpha = if (clearKeyButton.isEnabled) 1f else DISABLED_ALPHA
    }

    private fun options(): AggregateOptions? {
        if (selectedAdapter != SearchAdapter.AGGREGATE) return AggregateOptions()
        val raw = searx.text.toString().trim()
        val address = if (raw.isEmpty()) null else SearchEndpoint.aggregateEndpoint(raw) ?: run {
            searx.error = getString(R.string.aggregate_invalid)
            searx.requestFocus()
            return null
        }
        return AggregateOptions(address, bing.isChecked, pages.isChecked)
    }

    private fun sources(channels: List<SearchChannel>) = channels.joinToString("\n") {
        val label = if (it.name == "GenshinNews") getString(R.string.aggregate_official_news) else it.name
        if (it.error == null) getString(R.string.aggregate_kept, label, it.kept)
        else label + " · " + getString(when {
            it.cutoff -> R.string.aggregate_slow
            it.error == SearchErrorKind.RATE_LIMITED -> R.string.chat_search_rate_limited
            it.error == SearchErrorKind.TIMEOUT -> R.string.chat_search_timeout
            it.error == SearchErrorKind.NETWORK -> R.string.chat_search_network
            it.error == SearchErrorKind.UNAUTHORIZED -> R.string.chat_free_denied
            else -> R.string.chat_search_response
        }) + (it.httpCode?.let { code -> " (HTTP $code)" } ?: "")
    }

    private fun canPreviewSaved(): Boolean = settings?.let {
        it.adapter == selectedAdapter && it.adapter in setOf(SearchAdapter.DEEPSEEK, SearchAdapter.BING) &&
            it.endpoint == selectedAdapter.defaultEndpoint && it.isConfigured && !it.allowInsecureHttp &&
            !it.apiKeyUnreadable && (it.adapter.requiresKey || !it.hasApiKey)
    } == true

    /** No draft key or chat history is sent. Closing progress cancels I/O. */
    private fun previewSearch() {
        if (!loaded || saving || clearingKey) return
        if (rejectCredentialInEndpoint()) return
        if (!selectedAdapter.fixedAnonymous && (!canPreviewSaved() ||
                endpointInput.text.toString().trim() != selectedAdapter.defaultEndpoint ||
                allowHttpCheck.isChecked || !keyInput.text.isNullOrBlank())) {
            showError(getString(R.string.settings_search_save_first))
            return
        }
        val limit = SearchSettingsForm.parseResults(resultsInput.text.toString(), selectedAdapter.resultLimit)
        val seconds = SearchSettingsForm.parseTimeout(timeoutInput.text.toString())
        if (limit == null || seconds == null) {
            showError(if (limit == null) getString(R.string.settings_search_results_invalid, 1, selectedAdapter.resultLimit)
                else getString(R.string.settings_search_timeout_invalid, 5, 60))
            return
        }
        clearError()
        val base = if (selectedAdapter.fixedAnonymous) SearchSettings(selectedAdapter, selectedAdapter.defaultEndpoint)
            else settings ?: return
        val config = base.copy(maxResults = limit, timeoutSeconds = seconds, aggregate = options() ?: return)
        val input = EditText(this).apply {
            hint = getString(R.string.settings_search_preview_hint)
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            filters = arrayOf(android.text.InputFilter.LengthFilter(200))
        }
        val prompt = PressAlertDialogBuilder(this)
            .setTitle(providerName(selectedAdapter))
            .setMessage(if (selectedAdapter == SearchAdapter.AGGREGATE) R.string.aggregate_preview
                else if (selectedAdapter.requiresKey) R.string.settings_search_paid_preview
                else R.string.settings_search_preview_notice)
            .setView(input)
            .setPositiveButton(R.string.settings_search_preview_go, null)
            .setNegativeButton(R.string.common_cancel, null).show()
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val query = input.text.toString().trim()
            val link = UserPage.looksLikeCommand(query)
            if (link) {
                val problem = when {
                    config.adapter != SearchAdapter.AGGREGATE -> R.string.aggregate_link_provider
                    !config.aggregate.pages -> R.string.aggregate_disabled
                    UserPage.requested(query) == null -> R.string.aggregate_link_unavailable
                    else -> null
                }
                if (problem != null) {
                    input.error = getString(problem)
                    return@setOnClickListener
                }
            } else if (TurnSearchPolicy.includesUrl(query) || !TurnSearchPolicy.permitsQuery(query, null, false)) {
                input.error = getString(R.string.settings_search_preview_invalid)
                return@setOnClickListener
            }
            prompt.dismiss()
            runPreview(config, query)
        }
    }

    private fun runPreview(config: SearchSettings, query: String) {
        val progress = PressAlertDialogBuilder(this)
            .setMessage(R.string.chat_search_mode_searching)
            .setNegativeButton(R.string.common_cancel, null).show()
        val job = lifecycleScope.launch {
            var title = query
            val message = try {
                val key = if (config.adapter.fixedAnonymous) null else {
                    val saved = repo.loadForRequest()
                    if (saved.settings != settings || saved.settings.adapter != config.adapter ||
                        saved.settings.endpoint != config.endpoint || !canPreviewSaved()) {
                        throw SearchException("Settings changed", SearchErrorKind.NOT_CONFIGURED)
                    }
                    saved.apiKey
                }
                val start = System.nanoTime()
                val link = UserPage.looksLikeCommand(query)
                val response = if (link) {
                    container.searchClient.readUserPage(config, "summary", query, SearchFilters(), null, DispatchPermit())
                } else container.searchClient.searchWithQuery(config, key, query)
                val elapsed = (System.nanoTime() - start) / 1_000_000
                title = if (link) UserPage.requested(query)?.url?.host ?: providerName(config.adapter) else response.executedQuery
                val excerpts = response.results.count { it.bodyExcerpt != null }
                val stats = response.candidateCount?.let {
                    getString(R.string.chat_search_stats, it.toString(), response.results.size, excerpts, elapsed)
                } ?: getString(R.string.chat_search_kept, response.results.size, excerpts, elapsed)
                val details = response.results.mapIndexed { index, row ->
                    val score = row.score?.let { getString(R.string.chat_search_score, it.toString()) }
                    listOfNotNull("${index + 1}. ${row.title}", row.url,
                        row.publishedAt?.let { getString(R.string.aggregate_published, it) },
                        row.updatedAt?.let { getString(R.string.aggregate_updated, it) },
                        score, row.snippet.takeUnless { it == row.bodyExcerpt },
                        row.bodyExcerpt?.let { getString(if (row.excerptFromFeed) R.string.aggregate_feed_body else R.string.aggregate_body) + "\n" + it })
                        .joinToString("\n")
                }.joinToString("\n\n").ifBlank {
                    val reason = SearchPrompt.emptyReason(response.candidateCount, response.pageNotes)
                    if (link) "" else getString(SearchTurnDiagnostics.emptyMessage(reason, config.adapter.fixedAnonymous))
                }
                val summary = sources(response.channels)
                val pagesInfo = if (config.adapter == SearchAdapter.AGGREGATE && config.aggregate.pages) getString(R.string.aggregate_extracts,
                    response.results.count { it.excerptFromFeed }, response.pagesAttempted) else ""
                val notes = response.pageNotes.mapNotNull {
                    when (it) {
                        "disabled" -> R.string.aggregate_disabled
                        "proxy" -> R.string.aggregate_proxy
                        "page_prefix" -> R.string.aggregate_page_prefix
                        "article_timeout_summary_fallback" -> R.string.aggregate_slow_article
                        "ineligible_url", "structured_only" -> R.string.aggregate_page_skip
                        "too_short", "unrelated" -> R.string.aggregate_page_no_match
                        "date_unverified_or_outside_range" -> R.string.aggregate_date_missing.takeIf { response.results.isNotEmpty() }
                        "verified_candidate" -> R.string.aggregate_verified_candidate
                        "subject_only_retry" -> R.string.aggregate_subject_only
                        "table_row" -> R.string.aggregate_table_row
                        "redirect", "oversize", "attachment", "robots", "unsupported_type" -> R.string.aggregate_page_rejected
                        "timeout", "budget_exhausted", "network", "bad_response", "http_error" -> R.string.aggregate_page_request
                        else -> null
                    }
                }.distinct().joinToString("\n") { getString(it) }
                listOf(stats, summary, pagesInfo, notes, details).filter { it.isNotBlank() }.joinToString("\n\n")
            } catch (e: CancellationException) {
                throw e
            } catch (e: SearchException) {
                getString(when (e.kind) {
                    SearchErrorKind.LOCAL_COMPATIBILITY -> R.string.chat_search_local_incompatible
                    SearchErrorKind.RATE_LIMITED -> R.string.chat_search_rate_limited
                    SearchErrorKind.TIMEOUT -> R.string.chat_search_timeout
                    SearchErrorKind.UNAUTHORIZED -> if (!config.adapter.requiresKey) R.string.chat_free_denied
                        else R.string.chat_search_auth_failed
                    SearchErrorKind.INSUFFICIENT_BALANCE -> R.string.chat_search_insufficient_balance
                    SearchErrorKind.NETWORK -> R.string.chat_search_network
                    SearchErrorKind.BAD_RESPONSE -> R.string.chat_search_response
                    SearchErrorKind.RESPONSE_TOO_LARGE -> R.string.chat_search_oversize
                    else -> R.string.settings_search_save_first
                }) + if (e.channels.isEmpty()) "" else "\n\n" + sources(e.channels)
            } catch (_: Exception) {
                getString(R.string.settings_search_preview_failed)
            }
            if (!progress.isShowing || isFinishing || isDestroyed) return@launch
            progress.setOnDismissListener(null)
            progress.dismiss()
            PressAlertDialogBuilder(this@SearchSettingsActivity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.common_close, null).show()
                .findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
        progress.setOnDismissListener { job.cancel() }
    }

    // ---- Save ----

    private fun rejectCredentialInEndpoint(): Boolean {
        if (selectedAdapter.fixedAnonymous ||
            !SearchEndpoint.hasCredentials(endpointInput.text.toString())) return false
        showError(getString(R.string.settings_search_endpoint_credential))
        endpointInput.requestFocus()
        return true
    }

    private fun onSaveClicked() {
        if (loading || saving || clearingKey) return
        if (!loaded) {
            if (loadFailed) loadSettings()
            return
        }
        val current = settings ?: return
        clearError()
        if (rejectCredentialInEndpoint()) return

        val typedKey = if (selectedAdapter.fixedAnonymous) "" else keyInput.text?.toString()?.trim().orEmpty()
        val storedUsable = matchesStoredOrigin(current) &&
            current.hasApiKey && !current.apiKeyUnreadable
        if (selectedAdapter.requiresKey && typedKey.isEmpty() && !storedUsable) {
            // A provider that requires a key cannot be saved with no usable key; the
            // repository would either reject it or keep an undecryptable blob.
            showError(getString(R.string.settings_search_key_required, selectedAdapter.label))
            return
        }

        val maxResults = SearchSettingsForm.parseResults(resultsInput.text?.toString().orEmpty(), selectedAdapter.resultLimit)
        if (maxResults == null) {
            showError(
                getString(
                    R.string.settings_search_results_invalid,
                    SearchSettingsRepository.MIN_RESULTS,
                    selectedAdapter.resultLimit,
                ),
            )
            resultsInput.requestFocus()
            return
        }
        val timeoutSeconds = SearchSettingsForm.parseTimeout(timeoutInput.text?.toString().orEmpty())
        if (timeoutSeconds == null) {
            showError(
                getString(
                    R.string.settings_search_timeout_invalid,
                    SearchSettingsRepository.MIN_TIMEOUT_SECONDS,
                    SearchSettingsRepository.MAX_TIMEOUT_SECONDS,
                ),
            )
            timeoutInput.requestFocus()
            return
        }
        val endpoint = if (selectedAdapter.fixedAnonymous) selectedAdapter.defaultEndpoint
            else endpointInput.text?.toString()?.trim().orEmpty()
        val aggregate = options() ?: return
        val allowInsecure = !selectedAdapter.fixedAnonymous && allowHttpCheck.isChecked
        saving = true
        saveButton.setText(R.string.settings_search_saving)
        updateUiEnabled()
        lifecycleScope.launch {
            val result: Result<SearchSettings> = try {
                repo.save(
                    SearchSettingsDraft(
                        adapter = selectedAdapter,
                        aggregate = aggregate,
                        endpoint = endpoint,
                        apiKey = typedKey.takeIf { it.isNotEmpty() },
                        allowInsecureHttp = allowInsecure,
                        maxResults = maxResults,
                        timeoutSeconds = timeoutSeconds,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (isFinishing || isDestroyed) return@launch
            saving = false
            saveButton.setText(R.string.settings_search_save)
            result.fold(
                onSuccess = { saved ->
                    settings = saved
                    keyInput.setText("")
                    updateKeyState()
                    updateUiEnabled()
                    Toast.makeText(
                        this@SearchSettingsActivity,
                        R.string.settings_search_saved,
                        Toast.LENGTH_SHORT,
                    ).show()
                    finish()
                },
                onFailure = { error ->
                    updateKeyState()
                    updateUiEnabled()
                    showError(errorMessage(error, R.string.settings_search_save_failed))
                },
            )
        }
    }

    // ---- Clear key ----

    private fun confirmClearKey() {
        if (!loaded || loading || saving || clearingKey) return
        if (!hasStoredKey) return
        PressAlertDialogBuilder(this)
            .setTitle(R.string.settings_search_clear_title)
            .setMessage(R.string.settings_search_clear_message)
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.settings_search_clear_key) { _, _ -> clearStoredKey() }
            .show()
    }

    private fun clearStoredKey() {
        if (!loaded || loading || saving || clearingKey) return
        clearingKey = true
        clearError()
        updateUiEnabled()
        lifecycleScope.launch {
            val result: Result<Unit> = try {
                repo.clearApiKey()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (isFinishing || isDestroyed) return@launch
            clearingKey = false
            result.fold(
                onSuccess = {
                    val current = settings
                    if (current != null) {
                        settings = current.copy(hasApiKey = false, apiKeyUnreadable = false)
                    }
                    keyInput.setText("")
                    updateKeyState()
                    updateUiEnabled()
                    Toast.makeText(
                        this@SearchSettingsActivity,
                        R.string.settings_search_key_cleared,
                        Toast.LENGTH_SHORT,
                    ).show()
                },
                onFailure = { error ->
                    updateKeyState()
                    updateUiEnabled()
                    showError(errorMessage(error, R.string.settings_search_save_failed))
                },
            )
        }
    }

    // ---- Shared helpers ----

    private fun showError(message: String) {
        errorText.text = message
        errorText.visibility = View.VISIBLE
    }

    private fun clearError() {
        errorText.text = ""
        errorText.visibility = View.GONE
    }

    private fun errorMessage(error: Throwable, fallbackRes: Int): String {
        return getString(fallbackRes)
    }

    companion object {
        private const val DISABLED_ALPHA = 0.45f
    }
}
