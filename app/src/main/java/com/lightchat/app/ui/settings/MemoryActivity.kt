package com.lightchat.app.ui.settings

import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.data.MemoryPageOrder
import com.lightchat.app.data.MemoryRepository
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.domain.MemoryValidationError
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryBudget
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MemoryStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.lightchat.app.ui.PressAlertDialogBuilder

/**
 * Manual memory manager: list, filter, add/edit, archive, delete and roll
 * back to an earlier immutable version. Prompt injection itself happens from
 * ChatViewModel via MemoryRetrieval; this screen only edits persisted facts.
 */
class MemoryActivity : AppCompatActivity() {
    private lateinit var repo: MemoryRepository
    private lateinit var container: com.lightchat.app.AppContainer
    private val browser: MemoryBrowserViewModel by viewModels()
    private lateinit var search: EditText
    private lateinit var list: RecyclerView
    private lateinit var adapter: MemoryAdapter
    private lateinit var empty: TextView
    private lateinit var errorText: TextView
    private lateinit var loading: View
    private lateinit var retry: Button
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var pageLabel: TextView
    private var conversations: Map<String, Conversation> = emptyMap()
    private var profiles: List<ApiProfile> = emptyList()
    private var scopeFilter = 0
    private var statusFilter = 0
    private var orderFilter = 0
    private var renderGeneration = 0L
    private var lastDisplayedPage: Pair<MemoryPageFilter, Int>? = null

    private val scopes = listOf(
        MemoryScope.GLOBAL,
        MemoryScope.ASSISTANT,
        MemoryScope.CONVERSATION,
    )
    private val categories = listOf(
        MemoryCategory.FACT,
        MemoryCategory.PREFERENCE,
        MemoryCategory.PROJECT,
        MemoryCategory.EVENT,
        MemoryCategory.INSTRUCTION,
        MemoryCategory.OTHER,
    )
    private val sensitivities = listOf(
        MemorySensitivity.NORMAL,
        MemorySensitivity.PERSONAL,
        MemorySensitivity.SENSITIVE,
    )
    private val scopeFilterOptions = listOf<MemoryScope?>(null) + scopes
    private val statusFilterOptions = listOf<MemoryStatus?>(
        null, MemoryStatus.ACTIVE, MemoryStatus.ARCHIVED, MemoryStatus.SUPERSEDED, MemoryStatus.PENDING_REVIEW,
    )
    private val orders = listOf(MemoryPageOrder.RECENT, MemoryPageOrder.OLDEST)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        setContentView(R.layout.activity_memory)

        val app = application as LightChatApp
        container = app.container
        repo = container.memories

        search = findViewById(R.id.memorySearch)
        list = findViewById(R.id.memoryList)
        empty = findViewById(R.id.memoryEmpty)
        errorText = findViewById(R.id.memoryError)
        loading = findViewById(R.id.memoryLoading)
        retry = findViewById(R.id.memoryRetry)
        previous = findViewById(R.id.memoryPrevious)
        next = findViewById(R.id.memoryNext)
        pageLabel = findViewById(R.id.memoryPageLabel)
        val root = findViewById<View>(R.id.memoryRoot)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) applyInsets(root)

        adapter = MemoryAdapter { action, item ->
            // If a filter/page changed before the previous diff committed, ignore that
            // stale row rather than operate on a record the new page does not contain.
            val state = browser.state.value
            if (state.loading || state.items.none { it == item }) return@MemoryAdapter
            when (action) {
                MemoryAction.EDIT -> showEditor(item)
                MemoryAction.PIN -> togglePinned(item)
                MemoryAction.HISTORY -> showHistory(item)
                MemoryAction.ARCHIVE -> toggleArchive(item)
                MemoryAction.DELETE -> confirmDelete(item)
            }
        }
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.itemAnimator = null
        previous.setOnClickListener { browser.previous() }
        next.setOnClickListener { browser.next() }
        retry.setOnClickListener { browser.retry() }

        findViewById<ImageButton>(R.id.memoryBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.memoryAdd).setOnClickListener { showEditor(null) }
        findViewById<Button>(R.id.memoryBudget).setOnClickListener { showBudgets() }
        findViewById<Button>(R.id.memoryProposals).setOnClickListener {
            MemoryProposalReviewDialog.show(
                this, container.memoryProposals,
                conversationTitle = { id -> conversations[id]?.title },
                onApplied = { browser.refresh() },
            )
        }

        // A single ViewModel/SavedStateHandle owns filter state; widget restoration
        // must not restore a parallel stale selection during Activity recreation.
        search.isSaveEnabled = false
        search.setText(browser.rawQuery)
        search.setSelection(search.text.length)
        scopeFilter = scopeFilterOptions.indexOf(browser.selectedScope).coerceAtLeast(0)
        statusFilter = statusFilterOptions.indexOf(browser.selectedStatus).coerceAtLeast(0)
        orderFilter = orders.indexOf(browser.selectedOrder).coerceAtLeast(0)

        val scopeSpinner = findViewById<Spinner>(R.id.memoryScopeFilter)
        scopeSpinner.isSaveEnabled = false
        scopeSpinner.adapter = spinnerAdapter(
            listOf(getString(R.string.memory_filter_scope_all)) + scopes.map(::scopeName),
        )
        scopeSpinner.setSelection(scopeFilter)
        scopeSpinner.onItemSelectedListener = selectionListener { scopeFilter = it; applyFilter() }

        val statusSpinner = findViewById<Spinner>(R.id.memoryStatusFilter)
        statusSpinner.isSaveEnabled = false
        statusSpinner.adapter = spinnerAdapter(
            statusFilterOptions.map { it?.let(::statusName) ?: getString(R.string.memory_filter_status_all) },
        )
        statusSpinner.setSelection(statusFilter)
        statusSpinner.onItemSelectedListener = selectionListener { statusFilter = it; applyFilter() }

        val orderSpinner = findViewById<Spinner>(R.id.memorySort)
        orderSpinner.isSaveEnabled = false
        orderSpinner.adapter = spinnerAdapter(
            listOf(getString(R.string.memory_sort_recent), getString(R.string.memory_sort_oldest)),
        )
        orderSpinner.setSelection(orderFilter)
        orderSpinner.onItemSelectedListener = selectionListener { orderFilter = it; applyFilter() }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter(debounce = true)
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })

        applyFilter()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                browser.state.collect { state -> render(state) }
            }
        }
        loadMetadata()
    }

    private fun applyFilter(debounce: Boolean = false) {
        browser.browse(
            rawQuery = search.text?.toString().orEmpty(),
            scope = scopeFilterOptions.getOrNull(scopeFilter),
            status = statusFilterOptions.getOrNull(statusFilter),
            order = orders.getOrNull(orderFilter) ?: MemoryPageOrder.RECENT,
            scopeLabels = scopes.associateWith(::scopeName),
            categoryLabels = categories.associateWith { MemoryPolicy.categoryLabel(it, isZh()) },
            debounce = debounce,
        )
    }

    private fun applyInsets(root: View) {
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

    /** Conversation/profile metadata contains no message bodies and is loaded only once. */
    private fun loadMetadata() {
        lifecycleScope.launch {
            val loadedConversations = attempt { container.conversations.listConversations() }
            if (loadedConversations != null) {
                conversations = withContext(Dispatchers.Default) { loadedConversations.associateBy { it.id } }
            }
            attempt { container.apiProfiles.listProfiles() }?.let { profiles = it }
            render(browser.state.value)
        }
    }

    private fun render(state: MemoryBrowserState) {
        val ticket = ++renderGeneration
        loading.visibility = if (state.loading) View.VISIBLE else View.GONE
        errorText.visibility = if (state.failed) View.VISIBLE else View.GONE
        errorText.setText(R.string.memory_error_load)
        retry.visibility = if (state.failed) View.VISIBLE else View.GONE
        previous.isEnabled = !state.loading && !state.failed && state.canPrevious
        next.isEnabled = !state.loading && !state.failed && state.canNext
        pageLabel.text = if (state.loading) getString(R.string.memory_loading)
            else getString(R.string.memory_page_label, state.pageNumber, state.items.size)
        empty.visibility = if (!state.loading && !state.failed && state.items.isEmpty()) View.VISIBLE else View.GONE

        // A maximum of one page of immutable row data is formatted; the adapter
        // inflates and binds only visible cards. Stale async diffs cannot reveal rows.
        val rows = state.items.map(::displayRow)
        list.visibility = View.INVISIBLE
        adapter.submitList(rows) {
            if (ticket != renderGeneration) return@submitList
            if (!state.loading && rows.isNotEmpty()) {
                val page = state.filter to state.pageNumber
                if (lastDisplayedPage != null && lastDisplayedPage != page) list.scrollToPosition(0)
                lastDisplayedPage = page
                list.visibility = View.VISIBLE
            }
        }
    }

    private fun displayRow(item: MemoryItem): MemoryRow {
        val meta = getString(
            R.string.memory_meta,
            scopeLabel(item),
            MemoryPolicy.categoryLabel(item.category, isZh()),
            item.importance,
            item.version,
        )
        val extra = buildList {
            if (item.pinned) add(getString(R.string.memory_pinned_badge))
            if (item.status != MemoryStatus.ACTIVE) add(statusName(item.status))
            if (item.sensitivity != MemorySensitivity.NORMAL) add(sensitivityName(item.sensitivity))
        }
        val sourcesText = if (item.sources.isEmpty()) null else {
            val sourceNames = item.sources.map { source ->
                conversations[source.conversationId]?.title?.takeIf { it.isNotBlank() }
                    ?: shortId(source.conversationId)
            }.distinct()
            getString(R.string.memory_sources, sourceNames.joinToString(" / "))
        }
        return MemoryRow(item, if (extra.isEmpty()) meta else "$meta · ${extra.joinToString(" · ")}", sourcesText)
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private fun showEditor(existing: MemoryItem?) {
        val scroll = ScrollView(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        scroll.addView(form)

        form.addView(formLabel(R.string.memory_field_content))
        val contentInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 8
            gravity = android.view.Gravity.TOP
            setText(existing?.content.orEmpty())
        }
        form.addView(contentInput)

        form.addView(formLabel(R.string.memory_field_scope))
        val scopeSpinner = Spinner(this).apply {
            adapter = spinnerAdapter(scopes.map(::scopeName))
            setSelection(scopes.indexOf(existing?.scope ?: MemoryScope.GLOBAL).coerceAtLeast(0))
        }
        form.addView(scopeSpinner)

        form.addView(formLabel(R.string.memory_field_scope_id))
        val scopeIdInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
            setText(existing?.scopeId ?: defaultScopeId(existing?.scope ?: MemoryScope.GLOBAL, ""))
        }
        form.addView(scopeIdInput)
        var lastScope = existing?.scope ?: MemoryScope.GLOBAL
        val updateScopeVisibility = {
            scopeIdInput.visibility = if (lastScope == MemoryScope.GLOBAL) View.GONE else View.VISIBLE
        }
        updateScopeVisibility()
        scopeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val picked = scopes.getOrNull(position) ?: return
                if (picked != lastScope) {
                    lastScope = picked
                    scopeIdInput.setText(defaultScopeId(picked, ""))
                    updateScopeVisibility()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        form.addView(formLabel(R.string.memory_field_category))
        val categorySpinner = Spinner(this).apply {
            adapter = spinnerAdapter(categories.map { MemoryPolicy.categoryLabel(it, isZh()) })
            setSelection(categories.indexOf(existing?.category ?: MemoryCategory.FACT).coerceAtLeast(0))
        }
        form.addView(categorySpinner)

        form.addView(formLabel(R.string.memory_field_importance))
        val importanceInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            maxLines = 1
            setText((existing?.importance ?: 3).toString())
        }
        form.addView(importanceInput)

        form.addView(formLabel(R.string.memory_field_confidence))
        val confidenceInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            maxLines = 1
            setText((existing?.confidence ?: 0.8).toString())
        }
        form.addView(confidenceInput)

        form.addView(formLabel(R.string.memory_field_sensitivity))
        val sensitivitySpinner = Spinner(this).apply {
            adapter = spinnerAdapter(sensitivities.map(::sensitivityName))
            setSelection(sensitivities.indexOf(existing?.sensitivity ?: MemorySensitivity.NORMAL).coerceAtLeast(0))
        }
        form.addView(sensitivitySpinner)

        val pinnedBox = CheckBox(this).apply {
            text = getString(R.string.memory_field_pinned)
            isChecked = existing?.pinned ?: false
        }
        form.addView(pinnedBox)

        val dialog = PressAlertDialogBuilder(this)
            .setTitle(if (existing == null) R.string.memory_dialog_add_title else R.string.memory_dialog_edit_title)
            .setView(scroll)
            .setPositiveButton(R.string.memory_save, null)
            .setNegativeButton(R.string.memory_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val scope = scopes.getOrNull(scopeSpinner.selectedItemPosition) ?: MemoryScope.GLOBAL
                val category = categories.getOrNull(categorySpinner.selectedItemPosition) ?: MemoryCategory.FACT
                val sensitivity = sensitivities.getOrNull(sensitivitySpinner.selectedItemPosition) ?: MemorySensitivity.NORMAL
                val content = contentInput.text?.toString().orEmpty()
                val scopeId = scopeIdInput.text?.toString().orEmpty()
                val importance = importanceInput.text?.toString()?.trim()?.toIntOrNull()
                val confidence = confidenceInput.text?.toString()?.trim()?.toDoubleOrNull()
                if (importance == null) {
                    toast(getString(R.string.memory_error_importance))
                    return@setOnClickListener
                }
                if (confidence == null) {
                    toast(getString(R.string.memory_error_confidence))
                    return@setOnClickListener
                }
                val error = MemoryPolicy.validateDraft(scope, scopeId, content, importance, confidence)
                if (error != null) {
                    toast(validationMessage(error))
                    return@setOnClickListener
                }
                val normalizedScopeId = MemoryPolicy.normalizeScopeId(scope, scopeId).orEmpty()
                val now = System.currentTimeMillis()
                val sources = existing?.sources?.toMutableList() ?: mutableListOf()
                if (scope == MemoryScope.CONVERSATION && sources.none { it.conversationId == normalizedScopeId }) {
                    sources.add(MemorySource(normalizedScopeId))
                } else if (sources.isEmpty()) {
                    container.preferences.lastConversationId?.let { sources.add(MemorySource(it)) }
                }
                val draft = MemoryItem(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    scope = scope,
                    scopeId = normalizedScopeId,
                    category = category,
                    content = MemoryPolicy.normalizeContent(content),
                    sources = sources,
                    confidence = confidence,
                    importance = importance,
                    sensitivity = sensitivity,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                    lastAccessedAt = existing?.lastAccessedAt,
                    validUntil = existing?.validUntil,
                    version = existing?.version ?: 1,
                    status = existing?.status ?: MemoryStatus.ACTIVE,
                    embeddingReference = existing?.embeddingReference,
                    pinned = pinnedBox.isChecked,
                )
                lifecycleScope.launch {
                    val saved = attempt {
                        repo.save(draft, if (existing == null) "manual create" else "manual edit")
                    }
                    if (saved == null) {
                        toast(getString(R.string.memory_error_saved))
                    } else {
                        toast(getString(R.string.memory_saved))
                        dialog.dismiss()
                        browser.refresh()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showHistory(item: MemoryItem) {
        lifecycleScope.launch {
            val versions = attempt { repo.versions(item.id) }
            if (versions == null) {
                toast(getString(R.string.memory_error_load))
                return@launch
            }
            val box = LinearLayout(this@MemoryActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), dp(8))
            }
            if (versions.isEmpty()) {
                box.addView(styledTextView(R.style.TextAppearance_LightChat_Secondary).apply {
                    text = getString(R.string.memory_history_empty)
                })
            }
            val dialogRef = arrayOfNulls<AlertDialog>(1)
            for (version in versions.sortedByDescending { it.version }) {
                val row = LinearLayout(this@MemoryActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                }
                row.addView(styledTextView(R.style.TextAppearance_LightChat_Secondary).apply {
                    text = getString(
                        R.string.memory_version_line,
                        version.version,
                        formatTime(version.changedAt),
                        statusName(version.status),
                    )
                })
                row.addView(styledTextView(R.style.TextAppearance_LightChat_Body).apply {
                    text = version.content
                    setPadding(0, dp(4), 0, 0)
                })
                if (!version.reason.isNullOrBlank()) {
                    row.addView(styledTextView(R.style.TextAppearance_LightChat_Secondary).apply {
                        text = getString(R.string.memory_version_reason, version.reason)
                    })
                }
                if (version.version != item.version) {
                    row.addView(action(R.string.memory_rollback) {
                        lifecycleScope.launch {
                            val restored = attempt { repo.rollback(item.id, version.version) }
                            if (restored == null) {
                                toast(getString(R.string.memory_error_saved))
                            } else {
                                toast(getString(R.string.memory_rollback_done, version.version))
                                dialogRef[0]?.dismiss()
                                browser.refresh()
                            }
                        }
                    })
                }
                box.addView(row)
            }
            val scroll = ScrollView(this@MemoryActivity).apply { addView(box) }
            dialogRef[0] = PressAlertDialogBuilder(this@MemoryActivity)
                .setTitle(R.string.memory_history_title)
                .setView(scroll)
                .setNegativeButton(R.string.memory_cancel, null)
                .show()
        }
    }

    private fun toggleArchive(item: MemoryItem) {
        val next = if (item.status == MemoryStatus.ACTIVE) MemoryStatus.ARCHIVED else MemoryStatus.ACTIVE
        lifecycleScope.launch {
            val updated = attempt { repo.setStatus(item.id, next, "settings toggle") } == true
            if (updated) browser.refresh() else toast(getString(R.string.memory_error_saved))
        }
    }

    private fun togglePinned(item: MemoryItem) {
        lifecycleScope.launch {
            val updated = attempt { repo.setPinned(item.id, !item.pinned) } == true
            if (updated) browser.refresh() else toast(getString(R.string.memory_error_saved))
        }
    }

    private fun showBudgets() {
        val scroll = ScrollView(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        scroll.addView(form)
        form.addView(styledTextView(R.style.TextAppearance_LightChat_Secondary).apply {
            text = getString(R.string.memory_budget_hint)
            setPadding(0, 0, 0, dp(8))
        })
        val inputs = ArrayList<Triple<MemoryScope, EditText, EditText>>()
        for (scope in scopes) {
            val current = container.preferences.memoryBudget(scope)
            form.addView(styledTextView(R.style.TextAppearance_LightChat_Body).apply {
                text = getString(R.string.memory_budget_scope_heading, scopeName(scope))
                setPadding(0, dp(10), 0, 0)
            })
            form.addView(formLabel(R.string.memory_budget_items))
            val itemsInput = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                maxLines = 1
                setText(current.maxItems.toString())
            }
            form.addView(itemsInput)
            form.addView(formLabel(R.string.memory_budget_tokens))
            val tokensInput = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                maxLines = 1
                setText(current.maxTokens.toString())
            }
            form.addView(tokensInput)
            inputs += Triple(scope, itemsInput, tokensInput)
        }
        val dialog = PressAlertDialogBuilder(this)
            .setTitle(R.string.memory_budget_title)
            .setView(scroll)
            .setPositiveButton(R.string.memory_save, null)
            .setNegativeButton(R.string.memory_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = inputs.map { (scope, itemsInput, tokensInput) ->
                    val items = itemsInput.text?.toString()?.trim()?.toIntOrNull()
                    val tokens = tokensInput.text?.toString()?.trim()?.toIntOrNull()
                    if (items == null || tokens == null ||
                        items !in MemoryBudget.MIN_ITEMS..MemoryBudget.MAX_ITEMS ||
                        tokens !in MemoryBudget.MIN_TOKENS..MemoryBudget.MAX_TOKENS
                    ) {
                        null
                    } else {
                        scope to MemoryBudget(items, tokens)
                    }
                }
                if (parsed.any { it == null }) {
                    toast(getString(R.string.memory_budget_invalid))
                    return@setOnClickListener
                }
                for (entry in parsed) {
                    if (entry == null) continue
                    container.preferences.setMemoryBudget(entry.first, entry.second)
                }
                toast(getString(R.string.memory_budget_saved))
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun confirmDelete(item: MemoryItem) {
        PressAlertDialogBuilder(this)
            .setTitle(R.string.memory_delete_title)
            .setMessage(R.string.memory_delete_confirm)
            .setPositiveButton(R.string.memory_delete) { _, _ ->
                lifecycleScope.launch {
                    val deleted = attempt { repo.delete(item.id) } == true
                    toast(getString(if (deleted) R.string.memory_deleted else R.string.memory_error_saved))
                    if (deleted) browser.refresh()
                }
            }
            .setNegativeButton(R.string.memory_cancel, null)
            .show()
    }

    private fun defaultScopeId(scope: MemoryScope, fallback: String): String {
        val currentConversation = container.preferences.lastConversationId
        return when (scope) {
            MemoryScope.GLOBAL -> ""
            MemoryScope.CONVERSATION -> currentConversation ?: fallback
            MemoryScope.ASSISTANT -> conversations[currentConversation]?.profileId
                ?: profiles.firstOrNull()?.id
                ?: fallback
        }
    }

    private fun validationMessage(error: MemoryValidationError): String = getString(
        when (error) {
            MemoryValidationError.EMPTY -> R.string.memory_error_empty
            MemoryValidationError.TOO_LONG -> R.string.memory_error_long
            MemoryValidationError.SCOPE_ID_REQUIRED,
            MemoryValidationError.SCOPE_ID_TOO_LONG,
            -> R.string.memory_error_scope
            MemoryValidationError.IMPORTANCE_OUT_OF_RANGE -> R.string.memory_error_importance
            MemoryValidationError.CONFIDENCE_OUT_OF_RANGE -> R.string.memory_error_confidence
            MemoryValidationError.CREDENTIAL -> R.string.memory_error_credential
        },
    )

    private fun scopeName(scope: MemoryScope): String = getString(
        when (scope) {
            MemoryScope.GLOBAL -> R.string.memory_scope_global
            MemoryScope.ASSISTANT -> R.string.memory_scope_assistant
            MemoryScope.CONVERSATION -> R.string.memory_scope_conversation
        },
    )

    private fun scopeLabel(item: MemoryItem): String {
        val name = scopeName(item.scope)
        return if (item.scope == MemoryScope.GLOBAL) name else "$name · ${shortId(item.scopeId)}"
    }

    private fun statusName(status: MemoryStatus): String = when (status) {
        MemoryStatus.ACTIVE -> getString(R.string.memory_status_active)
        MemoryStatus.ARCHIVED -> getString(R.string.memory_status_archived)
        MemoryStatus.SUPERSEDED -> getString(R.string.memory_status_superseded)
        MemoryStatus.PENDING_REVIEW -> getString(R.string.memory_status_pending_review)
        else -> getString(R.string.memory_status_other, status.name)
    }

    private fun sensitivityName(sensitivity: MemorySensitivity): String = getString(
        when (sensitivity) {
            MemorySensitivity.NORMAL -> R.string.memory_sensitivity_normal
            MemorySensitivity.PERSONAL -> R.string.memory_sensitivity_personal
            MemorySensitivity.SENSITIVE -> R.string.memory_sensitivity_sensitive
        },
    )

    private fun shortId(id: String): String = if (id.length <= 10) id else id.take(8) + "…"

    private fun formatTime(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(time))

    private fun isZh(): Boolean = Locale.getDefault().language.startsWith("zh")

    private fun spinnerAdapter(labels: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun selectionListener(onSelected: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelected(position)
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }

    private fun formLabel(textRes: Int): TextView =
        styledTextView(R.style.TextAppearance_LightChat_Secondary).apply {
            text = getString(textRes)
            setPadding(0, dp(10), 0, dp(2))
        }

    private fun action(textRes: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = getString(textRes)
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.lc_accent))
            setBackgroundResource(R.drawable.bg_settings_row_ripple)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
        }

    private fun styledTextView(styleRes: Int): TextView =
        TextView(this, null, 0, styleRes).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
