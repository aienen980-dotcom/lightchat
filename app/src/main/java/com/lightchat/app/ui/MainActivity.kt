package com.lightchat.app.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.View
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.AnimationUtils
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextSwitcher
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.AttachmentLimits
import com.lightchat.app.domain.ModelCapabilityGate
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.ui.chat.ToolMarkupFilter
import com.lightchat.app.model.capabilities
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.ui.chat.ChatAdapter
import com.lightchat.app.ui.chat.ChatReceivedTextReader
import com.lightchat.app.ui.chat.MessageHolderKey
import com.lightchat.app.ui.chat.REASONING_WHOLE_COPY_CHARS
import com.lightchat.app.ui.chat.ChatOptionsModelKey
import com.lightchat.app.ui.chat.ChatOptionsSaveInteraction
import com.lightchat.app.ui.chat.ChatOptionsSheetRules
import com.lightchat.app.ui.chat.SaveSheetEffect
import com.lightchat.app.ui.chat.ChatWaitPhase
import com.lightchat.app.ui.chat.ChatWaitOwner
import com.lightchat.app.ui.chat.ChatWaitingMotion
import com.lightchat.app.ui.chat.ChatWaitingRules
import com.lightchat.app.ui.chat.ComposerCollapseScope
import com.lightchat.app.ui.chat.ComposerSendCollapse
import com.lightchat.app.ui.chat.TechnicalDetailsExpansion
import com.lightchat.app.ui.chat.ThinkingLevelSlider
import com.lightchat.app.ui.chat.ChatNotice
import com.lightchat.app.ui.chat.ChatScreenMode
import com.lightchat.app.ui.chat.ChatScreenRules
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.ChatUiState
import com.lightchat.app.ui.chat.ChatUsageFormatting
import com.lightchat.app.ui.chat.ChatViewModel
import com.lightchat.app.ui.chat.ChatLifecyclePolicy
import com.lightchat.app.ui.chat.ComposerDraft
import com.lightchat.app.ui.chat.ConversationAdapter
import com.lightchat.app.ui.chat.ConversationRunRegistry
import com.lightchat.app.ui.chat.OrdinaryRunScreenProjection
import com.lightchat.app.ui.chat.OrdinaryRunScreenRules
import com.lightchat.app.ui.chat.RunStopControl
import com.lightchat.app.ui.chat.ConversationRunPhase
import com.lightchat.app.ui.chat.ScrollFollowController
import com.lightchat.app.ui.chat.ordinaryRunLabel
import com.lightchat.app.ui.chat.NoticeAction
import com.lightchat.app.ui.chat.PendingAttachment
import com.lightchat.app.ui.chat.PendingThumbnailBinding
import com.lightchat.app.ui.chat.AttachmentPreviews
import com.lightchat.app.ui.chat.decodePendingThumbnailBatch
import com.lightchat.app.ui.settings.SettingsActivity
import com.lightchat.app.ui.settings.SearchSettingsActivity
import com.lightchat.app.ui.settings.MemoryPrivacyDialog
import com.lightchat.app.ui.settings.MemoryProposalReviewDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Chat screen: message list, composer, model selector, history drawer and the
 * model/rename/edit/delete dialogs. All chat state lives in [ChatViewModel]; this
 * Activity only renders snapshots and forwards user input, so a rotation keeps the
 * running stream and its partial output.
 */
class MainActivity : AppCompatActivity(), ChatAdapter.Callbacks, ConversationAdapter.Callbacks {

    private val viewModel: ChatViewModel by viewModels()

    private lateinit var root: View
    private lateinit var mainContent: View
    private lateinit var topBar: View
    private lateinit var titleView: TextView
    private lateinit var modelPicker: View
    private lateinit var modelName: TextView
    private lateinit var messageList: RecyclerView
    private lateinit var emptyState: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptyPrivacy: TextView
    private lateinit var temporaryPanel: View
    private lateinit var temporaryTextOnly: TextView
    private lateinit var temporaryEntry: ImageButton
    private lateinit var runtimeLimitEntry: ImageButton
    private lateinit var memoryPrivacyEntry: ImageButton
    private lateinit var temporaryEnd: View
    private lateinit var otherGeneration: TextView
    private val waitingMotion = ChatWaitingMotion()
    private val composerCollapse = ComposerSendCollapse()
    private lateinit var banner: View
    private lateinit var bannerText: TextView
    private lateinit var bannerAction: TextView
    private lateinit var optionsRow: View
    private lateinit var thinkingButton: ImageButton
    private lateinit var usageRow: View
    private lateinit var usageToggle: ImageButton
    private lateinit var usageDetails: View
    private data class ChatUsageOwner(val target: ChatTarget?, val unsavedDraftToken: String?)
    private val conversationDetails = TechnicalDetailsExpansion<ChatUsageOwner>(maxExpanded = 1)
    private val uiTicker = Handler(Looper.getMainLooper())
    private var waitingOwnerSeen: ChatWaitOwner? = null
    private var waitingStartedAt = 0L
    private var tickerScheduled = false
    private val tickRunnable = object : Runnable {
        override fun run() {
            tickerScheduled = false
            tickUi()
        }
    }
    private lateinit var contextUsageView: TextView
    private lateinit var sessionUsageView: TextView
    private lateinit var composer: View
    private lateinit var input: EditText
    private lateinit var sendButton: View
    private lateinit var stopButton: View
    private lateinit var attachButton: View
    private lateinit var pendingScroll: HorizontalScrollView
    private lateinit var pendingRow: LinearLayout
    private lateinit var drawerOverlay: View
    private lateinit var drawerScrim: View
    private lateinit var drawerPanel: View
    private lateinit var drawerTitle: TextView
    private lateinit var menuButton: View
    private lateinit var conversationList: RecyclerView
    private lateinit var drawerEmpty: TextView

    private lateinit var adapter: ChatAdapter
    private lateinit var conversationAdapter: ConversationAdapter
    private var receivedReader: ChatReceivedTextReader? = null

    private var currentState = ChatUiState()
    private var drawerOpen = false
    private var drawerWidthPx = 0
    private var edgeToEdge = false

    /** Whether new content should keep the end of the conversation visible. */
    private val scrollFollow = ScrollFollowController()
    private var lastConversationId: String? = null
    private var lastMessageCount = 0
    private var lastLastMessageId: String? = null
    private val pendingThumbnailBinding = PendingThumbnailBinding<PendingAttachmentSnapshot>()
    private var pendingThumbnailJob: Job? = null
    private var renderingDraft = false
    private var renderedComposerToken: String? = null
    private var pickerDraftToken: String? = null

    private data class PendingAttachmentSnapshot(
        val draftToken: String?,
        val items: List<PendingAttachment>,
    )

    private data class PendingThumbnailRequest(val thumb: ImageView, val path: String)

    private val pickAttachment = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val token = pickerDraftToken
        pickerDraftToken = null
        if (uri != null && token != null && viewModel.state.value.canImportAttachments) {
            viewModel.addAttachment(uri, token)
        }
    }

    private val attachmentMimeTypes = arrayOf(
        "image/*",
        "text/*",
        "application/pdf",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/octet-stream",
    )

    /** Scroll anchor saved across rotation / recreation for the same conversation. */
    private data class ScrollRestore(
        val conversationId: String?,
        val autoFollow: Boolean,
        val position: Int,
        val offset: Int,
    )

    private var pendingRestore: ScrollRestore? = null

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (drawerOpen) {
                closeDrawer()
            } else if (viewModel.state.value.activeTarget is ChatTarget.Temporary) {
                endTemporaryChat()
            } else {
                // A state transition can finish before the next rendered snapshot.
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android 11+ draws edge-to-edge and applies bar/IME insets manually. On Android 10
        // keep the decor fitting system windows: the system pads bars and adjustResize moves
        // the composer above the keyboard, avoiding double padding and IME overlap.
        edgeToEdge = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        WindowCompat.setDecorFitsSystemWindows(window, !edgeToEdge)
        setContentView(R.layout.activity_main)

        val liveTarget = viewModel.state.value.activeTarget
        val mayRestore = ChatScreenRules.canSaveActivity(liveTarget, liveTarget)
        pendingRestore = if (mayRestore) readScrollRestore(savedInstanceState) else null
        pickerDraftToken = if (mayRestore) savedInstanceState?.getString(KEY_PICKER_DRAFT_TOKEN) else null
        bindViews()
        applySystemBars()
        setupInsets()
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                updateDrawerWidth()
                if (scrollFollow.following) schedulePin()
            }
        }
        setupLists()
        setupDrawer()
        setupComposer()
        if (mayRestore && savedInstanceState != null &&
            savedInstanceState.getString(KEY_COMPOSER_TOKEN) == viewModel.composerDraft.value.token
        ) {
            val length = input.text.length
            val start = savedInstanceState.getInt(KEY_COMPOSER_SELECTION_START, length).coerceIn(0, length)
            val end = savedInstanceState.getInt(KEY_COMPOSER_SELECTION_END, length).coerceIn(0, length)
            input.setSelection(start, end)
        }
        setupListeners()
        onBackPressedDispatcher.addCallback(this, backCallback)
        // On configuration recreation, a retained temporary draft must never
        // appear for a frame under the ordinary-chat title.
        render(viewModel.state.value)
        observeState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!ChatScreenRules.canSaveActivity(currentState.activeTarget, viewModel.state.value.activeTarget)) {
            // A temporary owner, including an in-flight UI transition, must
            // leave no Activity hierarchy text, picker token or scroll anchor
            // in a saved-state Bundle. The retained ViewModel is the sole owner.
            val previous = root.isSaveFromParentEnabled
            root.setSaveFromParentEnabled(false)
            try {
                super.onSaveInstanceState(outState)
            } finally {
                root.setSaveFromParentEnabled(previous)
            }
            return
        }
        super.onSaveInstanceState(outState)
        val layoutManager = messageList.layoutManager as? LinearLayoutManager
        val firstPosition = layoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val firstView = if (firstPosition != RecyclerView.NO_POSITION) {
            layoutManager?.findViewByPosition(firstPosition)
        } else {
            null
        }
        outState.putBoolean(KEY_SCROLL_PRESENT, true)
        outState.putBoolean(KEY_AUTO_FOLLOW, scrollFollow.following)
        outState.putInt(KEY_SCROLL_POSITION, firstPosition)
        outState.putInt(KEY_SCROLL_OFFSET, if (firstView != null) firstView.top - messageList.paddingTop else 0)
        outState.putString(KEY_CONVERSATION_ID, currentState.conversation?.id)
        outState.putString(KEY_PICKER_DRAFT_TOKEN, pickerDraftToken)
        outState.putString(KEY_COMPOSER_TOKEN, viewModel.composerDraft.value.token)
        outState.putInt(KEY_COMPOSER_SELECTION_START, input.selectionStart)
        outState.putInt(KEY_COMPOSER_SELECTION_END, input.selectionEnd)
    }

    private fun readScrollRestore(savedInstanceState: Bundle?): ScrollRestore? {
        if (savedInstanceState == null || !savedInstanceState.getBoolean(KEY_SCROLL_PRESENT, false)) {
            return null
        }
        return ScrollRestore(
            conversationId = savedInstanceState.getString(KEY_CONVERSATION_ID),
            autoFollow = savedInstanceState.getBoolean(KEY_AUTO_FOLLOW, true),
            position = savedInstanceState.getInt(KEY_SCROLL_POSITION, RecyclerView.NO_POSITION),
            offset = savedInstanceState.getInt(KEY_SCROLL_OFFSET, 0),
        )
    }

    override fun onStart() {
        super.onStart()
        viewModel.onForegroundChanged(true)
        if (::adapter.isInitialized) renderWaiting(viewModel.state.value)
        scheduleUiTicker()
    }

    override fun onStop() {
        stopUiTicker()
        if (::adapter.isInitialized) adapter.setWaiting(null, null)
        // Every stopped screen pauses ordinary not-yet-opened requests;
        // configuration recreation does not revoke the retained TEMP owner.
        ChatLifecyclePolicy.onStop(isChangingConfigurations) { foreground, retainTemporary ->
            viewModel.onForegroundChanged(foreground, retainTemporary)
        }
        // The next STARTED state collection will rebuild any preview still needed.
        cancelPendingThumbnails()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::adapter.isInitialized) renderWaiting(viewModel.state.value)
    }

    override fun onDestroy() {
        stopUiTicker()
        receivedReader?.close()
        receivedReader = null
        cancelPendingThumbnails()
        if (!ChatScreenRules.canSaveActivity(currentState.activeTarget, viewModel.state.value.activeTarget)) {
            messageList.adapter = null
            adapter.clearAfterPrivateDetach()
            messageList.recycledViewPool.clear()
            pendingRow.removeAllViews()
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Settings may have changed profiles, models or the default model while we were away.
        viewModel.refresh()
    }

    private fun bindViews() {
        root = findViewById(R.id.chat_root)
        mainContent = findViewById(R.id.chat_main)
        topBar = findViewById(R.id.chat_top_bar)
        titleView = findViewById(R.id.chat_title)
        modelPicker = findViewById(R.id.chat_model_picker)
        modelName = findViewById(R.id.chat_model_name)
        messageList = findViewById(R.id.chat_message_list)
        emptyState = findViewById(R.id.chat_empty_state)
        emptyTitle = findViewById(R.id.chat_empty_title)
        emptyPrivacy = findViewById(R.id.chat_empty_privacy_description)
        temporaryPanel = findViewById(R.id.chat_temporary_panel)
        temporaryTextOnly = findViewById(R.id.chat_temporary_text_only)
        temporaryEntry = findViewById(R.id.chat_drawer_temporary_chat)
        runtimeLimitEntry = findViewById(R.id.chat_drawer_run_limit)
        memoryPrivacyEntry = findViewById(R.id.chat_drawer_memory_privacy)
        temporaryEnd = findViewById(R.id.chat_temporary_end)
        otherGeneration = findViewById(R.id.chat_other_generation)
        banner = findViewById(R.id.chat_banner)
        bannerText = findViewById(R.id.chat_banner_text)
        bannerAction = findViewById(R.id.chat_banner_action)
        optionsRow = findViewById(R.id.chat_options_row)
        thinkingButton = findViewById(R.id.chat_thinking_button)
        usageRow = findViewById(R.id.chat_usage_row)
        usageToggle = findViewById(R.id.chat_usage_toggle)
        usageDetails = findViewById(R.id.chat_usage_details)
        contextUsageView = findViewById(R.id.chat_context_usage)
        sessionUsageView = findViewById(R.id.chat_session_usage)
        composer = findViewById(R.id.chat_composer)
        input = findViewById(R.id.chat_input)
        sendButton = findViewById(R.id.chat_send_button)
        stopButton = findViewById(R.id.chat_stop_button)
        attachButton = findViewById(R.id.chat_attach_button)
        pendingScroll = findViewById(R.id.chat_pending_scroll)
        pendingRow = findViewById(R.id.chat_pending_row)
        drawerOverlay = findViewById(R.id.chat_drawer_overlay)
        drawerScrim = findViewById(R.id.chat_drawer_scrim)
        drawerPanel = findViewById(R.id.chat_drawer_panel)
        drawerTitle = findViewById(R.id.chat_drawer_title)
        menuButton = findViewById(R.id.chat_menu_button)
        conversationList = findViewById(R.id.chat_conversation_list)
        drawerEmpty = findViewById(R.id.chat_drawer_empty)
    }

    private fun setupLists() {
        adapter = ChatAdapter(this)
        messageList.layoutManager = LinearLayoutManager(this)
        messageList.adapter = adapter
        messageList.itemAnimator = null
        messageList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                scrollFollow.onScrolled(dy, dy > 0 && !recyclerView.canScrollVertically(1))
            }
        })

        conversationAdapter = ConversationAdapter(this)
        conversationList.layoutManager = LinearLayoutManager(this)
        conversationList.adapter = conversationAdapter
        conversationList.itemAnimator = null
    }

    // ---------------------------------------------------------------------------------
    // Window insets and system bars
    // ---------------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun applySystemBars() {
        if (edgeToEdge) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.isNavigationBarContrastEnforced = false
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    private fun setupInsets() {
        if (!edgeToEdge) {
            // API 29: bars are padded by the decor and adjustResize handles the IME. Just
            // refresh layout-dependent values; never add the bar padding a second time.
            ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
                updateDrawerWidth()
                insets
            }
            ViewCompat.requestApplyInsets(root)
            return
        }
        val topBarLeft = topBar.paddingLeft
        val topBarTop = topBar.paddingTop
        val topBarRight = topBar.paddingRight
        val topBarBottom = topBar.paddingBottom
        val composerLeft = composer.paddingLeft
        val composerTop = composer.paddingTop
        val composerRight = composer.paddingRight
        val composerBottom = composer.paddingBottom
        val panelLeft = drawerPanel.paddingLeft
        val panelTop = drawerPanel.paddingTop
        val panelRight = drawerPanel.paddingRight
        val panelBottom = drawerPanel.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.setPadding(bars.left, 0, bars.right, 0)
            topBar.setPadding(topBarLeft, topBarTop + bars.top, topBarRight, topBarBottom)
            composer.setPadding(
                composerLeft,
                composerTop,
                composerRight,
                composerBottom + maxOf(bars.bottom, ime.bottom),
            )
            drawerPanel.setPadding(panelLeft, panelTop + bars.top, panelRight, panelBottom + bars.bottom)
            updateDrawerWidth()
            if (scrollFollow.following) schedulePin()
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    // ---------------------------------------------------------------------------------
    // State rendering
    // ---------------------------------------------------------------------------------

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { state -> render(state) } }
                launch { viewModel.composerDraft.collect { draft -> renderDraft(draft) } }
            }
        }
    }

    private fun screenMode(state: ChatUiState): ChatScreenMode =
        ChatScreenRules.present(
            state.loaded, state.streaming, state.activeTarget,
            state.activeRunIdentity, state.canImportAttachments,
        )

    private fun render(state: ChatUiState) {
        val previousTarget = currentState.activeTarget
        scrollFollow.onOwnerTransition(previousTarget, state.activeTarget)
        val mode = screenMode(state)
        val runUi = OrdinaryRunScreenRules.present(state)
        val privateTransition = ChatScreenRules.resetPrivateAdapter(previousTarget, state.activeTarget)
        currentState = state
        receivedReader?.let { reader ->
            if (reader.owner.target != state.activeTarget ||
                state.messages.none { it.id == reader.owner.messageId } ||
                !reader.keepIfCurrent()) {
                reader.close()
                receivedReader = null
            }
        }
        if (privateTransition) resetMessageUiForPrivateTransition()

        root.setSaveFromParentEnabled(!mode.temporary)
        titleView.text = if (mode.temporary) {
            getString(R.string.chat_temporary_title)
        } else {
            state.conversation?.title?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        }
        emptyTitle.setText(if (mode.temporary) R.string.chat_temporary_title else R.string.chat_welcome_title)
        emptyPrivacy.setText(
            if (mode.temporary) R.string.chat_temporary_empty_privacy else R.string.chat_empty_privacy,
        )
        temporaryPanel.visibility = if (mode.temporary) View.VISIBLE else View.GONE
        temporaryTextOnly.visibility =
            if (mode.temporary && !mode.showAttachments) View.VISIBLE else View.GONE
        temporaryEntry.visibility = if (mode.showTemporaryEntry) View.VISIBLE else View.GONE
        memoryPrivacyEntry.visibility = if (state.loaded && !mode.temporary) View.VISIBLE else View.GONE
        temporaryEntry.isEnabled = runUi.enableTemporaryEntry
        temporaryEntry.alpha = if (runUi.enableTemporaryEntry) 1f else 0.4f
        val temporaryWaiting = !runUi.enableTemporaryEntry &&
            (runUi.showOrdinarySummary || runUi.composerBusy)
        temporaryEntry.contentDescription = if (temporaryWaiting) {
            getString(R.string.chat_temporary_title) + ". " + getString(
                if (runUi.showOrdinarySummary) R.string.chat_run_temporary_wait else R.string.chat_run_preparing_wait,
            )
        } else {
            getString(R.string.chat_temporary_title)
        }
        renderOrdinaryRunStatus(state, runUi)
        renderWaiting(state, runUi)
        backCallback.isEnabled = drawerOpen || mode.temporary
        val imeOptions = if (mode.temporary) {
            input.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        } else {
            input.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING.inv()
        }
        if (input.imeOptions != imeOptions) input.imeOptions = imeOptions

        val name = state.selectedModelLabel?.takeIf { it.isNotBlank() } ?: getString(R.string.chat_model_select)
        val model = when {
            state.searching -> getString(R.string.chat_search_mode_searching) + " · " + name
            state.streaming && state.liveSourceCount > 0 -> getString(R.string.chat_search_live_sources, state.liveSourceCount, name)
            else -> name
        }
        if (modelName.text != model) modelName.text = model
        optionsRow.contentDescription = chatOptionsSummary(state, name)
        renderThinkingButton(state)
        renderUsage(state)
        renderBanner(state.notice)

        val showEmpty = state.loaded && (state.draft || mode.temporary) && state.messages.isEmpty()
        emptyState.visibility = if (showEmpty) View.VISIBLE else View.GONE
        messageList.visibility = if (showEmpty) View.GONE else View.VISIBLE

        val conversationId = state.conversation?.id
        val lastId = state.messages.lastOrNull()?.id
        val pending = pendingRestore
        val restoring = !mode.temporary && pending != null && state.loaded && pending.conversationId == conversationId
        if (pending != null && state.loaded && !restoring) {
            // A different/private conversation cannot consume this ordinary saved anchor.
            pendingRestore = null
        }
        val structureChanged = privateTransition || previousTarget != state.activeTarget ||
            conversationId != lastConversationId ||
            state.messages.size != lastMessageCount ||
            lastId != lastLastMessageId
        if (structureChanged) {
            lastConversationId = conversationId
            lastMessageCount = state.messages.size
            lastLastMessageId = lastId
        }
        val scrollAction = scrollFollow.onSnapshot(
            previousTarget, state.activeTarget, structureChanged, state.messages.isNotEmpty(),
            state.streaming || state.streamingMessageId != null,
            if (restoring) pending?.autoFollow else null,
        )

        adapter.submit(
            target = state.activeTarget,
            messages = state.messages,
            branchInfo = state.branchInfo,
            streamingMessageId = state.streamingMessageId,
            busy = state.streaming,
            liveReasoningPlainLength = state.liveReasoningPlainLength,
        )

        when (scrollAction) {
            ScrollFollowController.Action.RESTORE -> if (pending != null) {
                pendingRestore = null
                scheduleRestoreScroll(pending.position, pending.offset)
            }
            ScrollFollowController.Action.JUMP -> scheduleJumpToBottom()
            ScrollFollowController.Action.PIN -> schedulePin()
            ScrollFollowController.Action.NONE -> Unit
        }

        conversationAdapter.submit(
            state.conversations,
            (state.activeTarget as? ChatTarget.Persisted)?.id,
            mode.allowHistoryManagement,
            runUi.historyRuns,
        )
        val noConversations = state.loaded && state.conversations.isEmpty()
        drawerEmpty.visibility = if (noConversations) View.VISIBLE else View.GONE
        conversationList.visibility = if (noConversations) View.GONE else View.VISIBLE

        updateComposer(state)
        scheduleUiTicker()
    }

    private fun resetMessageUiForPrivateTransition() {
        conversationDetails.clear()
        // Old adapter rows, raw reasoning keys, Markdown holders and the pool
        // cannot survive the ownership switch as reusable private UI state.
        pendingRestore = null
        pickerDraftToken = null
        if (renderedComposerToken != currentState.draftToken) renderedComposerToken = null
        cancelPendingThumbnails()
        pendingRow.removeAllViews()
        val previous = adapter
        messageList.adapter = null
        previous.clearAfterPrivateDetach()
        messageList.recycledViewPool.clear()
        adapter = ChatAdapter(this)
        messageList.adapter = adapter
    }

    private fun renderOrdinaryRunStatus(state: ChatUiState, runUi: OrdinaryRunScreenProjection) {
        val pieces = ArrayList<String>(3)
        runUi.currentRun?.let {
            pieces += getString(R.string.chat_run_current_status, ordinaryRunLabel(this, it))
        }
        val birthPhase = runUi.firstDraftPhase
        if (birthPhase != null) {
            when (birthPhase) {
                ConversationRunPhase.RUNNING -> pieces += getString(R.string.chat_run_saving_first)
                ConversationRunPhase.QUEUED -> {
                    pieces += getString(R.string.chat_run_saving_first)
                    pieces += getString(R.string.chat_run_phase_queued)
                }
                ConversationRunPhase.CANCELLING -> pieces += getString(R.string.chat_run_phase_cancelling)
            }
        } else if (runUi.firstDraftWaiting) {
            // The visible composer is genuinely waiting on preparation/cleanup.
            // Other ordinary chats alone no longer block an independent new draft.
            pieces += getString(R.string.chat_run_preparing_wait)
        } else if (runUi.stopControl == RunStopControl.LEGACY_OTHER) {
            pieces += getString(R.string.chat_other_generation)
        } else if (state.loaded && runUi.composerBusy && runUi.currentRun == null &&
            runUi.stopControl == RunStopControl.NONE && !runUi.showOrdinarySummary
        ) {
            pieces += getString(R.string.chat_run_preparing_wait)
        }
        if (runUi.showOrdinarySummary) {
            // Slot counts are the core's actual values; lowering a limit can
            // temporarily leave more active slots than the new limit.
            pieces += getString(
                R.string.chat_run_summary, runUi.activeCount, runUi.queuedCount, runUi.limit,
            )
        }
        val status = pieces.joinToString("\n")
        if (otherGeneration.text != status) otherGeneration.text = status
        otherGeneration.visibility = if (pieces.isNotEmpty()) View.VISIBLE else View.GONE
        runtimeLimitEntry.visibility = if (runUi.showLimitControl) View.VISIBLE else View.GONE
        runtimeLimitEntry.isEnabled = runUi.showLimitControl
        runtimeLimitEntry.contentDescription = if (runUi.showLimitControl) {
            getString(R.string.chat_run_limit_label, runUi.limit)
        } else null
    }

    private fun renderWaiting(
        state: ChatUiState,
        projection: OrdinaryRunScreenProjection = OrdinaryRunScreenRules.present(state),
    ) {
        val visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !drawerOpen
        val waiting = waitingMotion.present(state, projection)
        val nowElapsed = SystemClock.elapsedRealtime()
        if (waiting == null) {
            waitingOwnerSeen = null
            waitingStartedAt = 0L
        } else if (waiting.owner != waitingOwnerSeen) {
            waitingOwnerSeen = waiting.owner
            waitingStartedAt = nowElapsed
        }
        val baseLabel = when (waiting?.phase) {
            ChatWaitPhase.SAVING -> getString(R.string.chat_run_saving_first)
            ChatWaitPhase.QUEUED -> waiting?.queuePosition?.takeIf { it > 0 }?.let {
                getString(R.string.chat_run_phase_queued_position, it)
            } ?: getString(R.string.chat_run_phase_queued)
            ChatWaitPhase.PREPARING -> getString(R.string.chat_wait_preparing)
            ChatWaitPhase.SEARCHING -> getString(R.string.chat_wait_searching)
            ChatWaitPhase.FIRST_RESPONSE -> getString(R.string.chat_wait_first_response)
            null -> ""
        }
        val label = if (waiting != null) {
            val seconds = ((nowElapsed - waitingStartedAt) / 1000L).coerceAtLeast(0L)
            getString(R.string.chat_wait_elapsed, baseLabel, seconds)
        } else ""
        if (::adapter.isInitialized) {
            val ownerId = waiting?.owner?.run?.runId ?: waiting?.owner?.attemptId
            adapter.setWaiting(if (visible && waiting != null) label else null, ownerId)
        }
    }

    private fun tickUi() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        renderWaiting(viewModel.state.value)
        if (::adapter.isInitialized) adapter.tickThinkingLabels(System.currentTimeMillis())
        scheduleUiTicker()
    }

    private fun scheduleUiTicker() {
        if (tickerScheduled || drawerOpen || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val waitingVisible = waitingMotion.present(viewModel.state.value) != null
        val thinking = ::adapter.isInitialized && adapter.hasActiveThinking()
        if (!waitingVisible && !thinking) return
        tickerScheduled = true
        uiTicker.postDelayed(tickRunnable, TIME_TICK_MS)
    }

    private fun stopUiTicker() {
        tickerScheduled = false
        uiTicker.removeCallbacks(tickRunnable)
    }

    private fun usageOwner(state: ChatUiState) =
        ChatUsageOwner(state.activeTarget, state.draftToken.takeIf { state.activeTarget == null })

    private fun renderUsage(state: ChatUiState) {
        val contextUsage = state.contextUsage
        if (!state.loaded || contextUsage == null) {
            usageRow.visibility = View.GONE
            usageDetails.visibility = View.GONE
            contextUsageView.text = ""
            sessionUsageView.text = ""
            return
        }
        val detail = conversationDetails.present(usageOwner(state), true)
        usageRow.visibility = View.VISIBLE
        usageDetails.visibility = if (detail.expanded) View.VISIBLE else View.GONE
        usageToggle.contentDescription = getString(
            if (detail.expanded) R.string.chat_usage_details_hide_cd else R.string.chat_usage_details_show_cd,
        )
        contextUsageView.text = if (detail.expanded) ChatUsageFormatting.formatContextUsage(this, contextUsage) else ""
        sessionUsageView.text = if (detail.expanded) ChatUsageFormatting.formatSessionUsage(this, state.sessionUsage) else ""
    }

    private fun renderBanner(notice: ChatNotice?) {
        if (notice == null) {
            banner.visibility = View.GONE
            return
        }
        banner.visibility = View.VISIBLE
        bannerText.text = notice.message
        when (notice.action) {
            NoticeAction.OPEN_SETTINGS -> {
                bannerAction.visibility = View.VISIBLE
                bannerAction.setText(R.string.chat_open_settings)
                bannerAction.setOnClickListener { openSettings() }
            }
            NoticeAction.OPEN_SEARCH_SETTINGS -> {
                bannerAction.visibility = View.VISIBLE
                bannerAction.setText(R.string.chat_search_open_settings)
                bannerAction.setOnClickListener { openSearchSettings() }
            }
            null -> {
                bannerAction.visibility = View.GONE
                bannerAction.setOnClickListener(null)
            }
        }
    }

    private fun updateComposer(state: ChatUiState) {
        renderComposerCollapse(state)
        val mode = screenMode(state)
        val runUi = OrdinaryRunScreenRules.present(state)
        val tokenMatches = renderedComposerToken == state.draftToken &&
            ChatScreenRules.acceptsComposerToken(renderedComposerToken, viewModel.composerDraft.value.token)
        val hasText = input.text?.toString()?.isNotBlank() == true
        val hasPending = mode.showAttachments && state.pendingAttachments.isNotEmpty()
        val canSend = tokenMatches && (hasText || hasPending) && !runUi.composerBusy && !state.generationSaving
        val hasStopControl = runUi.stopControl != RunStopControl.NONE
        sendButton.isEnabled = canSend
        sendButton.alpha = if (canSend) 1f else 0.4f
        sendButton.visibility = if (hasStopControl) View.GONE else View.VISIBLE
        stopButton.visibility = if (hasStopControl) View.VISIBLE else View.GONE
        stopButton.isEnabled = runUi.stopControl.actionable
        stopButton.alpha = if (runUi.stopControl.actionable) 1f else 0.4f
        stopButton.contentDescription = getString(when (runUi.stopControl) {
            RunStopControl.LEGACY_OTHER -> R.string.chat_stop_other_generation
            RunStopControl.CANCEL_QUEUED -> R.string.chat_run_cancel_queued
            RunStopControl.CANCEL_FIRST_DRAFT -> R.string.chat_run_cancel_first
            RunStopControl.CANCELLING -> R.string.chat_run_stop_cancelling
            else -> R.string.chat_stop
        })
        optionsRow.isEnabled = !runUi.composerBusy && !state.generationSaving
        modelPicker.isEnabled = optionsRow.isEnabled
        optionsRow.alpha = if (optionsRow.isEnabled) 1f else 0.45f
        val thinkingClickable = !runUi.composerBusy && !state.generationSaving
        thinkingButton.isEnabled = thinkingClickable
        thinkingButton.alpha = when {
            !thinkingClickable -> 0.45f
            !thinkingSupported(state) -> 0.45f
            else -> 1f
        }
        val canAttach = tokenMatches && mode.showAttachments && !runUi.composerBusy &&
            state.pendingAttachments.size < AttachmentLimits.MAX_PENDING_IMAGES
        attachButton.visibility = if (mode.showAttachments) View.VISIBLE else View.GONE
        attachButton.isEnabled = canAttach
        attachButton.alpha = if (canAttach) 1f else 0.4f
        renderPendingAttachments(if (mode.showAttachments) state.pendingAttachments else emptyList())
    }

    private fun renderComposerCollapse(state: ChatUiState) {
        val lines = if (composerCollapse.compact(state, viewModel.composerDraft.value)) 1 else MAX_COMPOSER_LINES
        if (input.maxLines != lines) input.maxLines = lines
    }

    private fun renderPendingAttachments(items: List<PendingAttachment>) {
        val snapshot = PendingAttachmentSnapshot(currentState.draftToken, items.toList())
        val ticket = pendingThumbnailBinding.begin(snapshot) ?: return
        pendingThumbnailJob?.cancel()
        pendingThumbnailJob = null
        pendingRow.removeAllViews()
        pendingScroll.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        val thumbnails = ArrayList<PendingThumbnailRequest>()
        for (item in items) {
            val chip = layoutInflater.inflate(R.layout.item_pending_attachment, pendingRow, false)
            val thumb = chip.findViewById<ImageView>(R.id.chat_pending_thumb)
            if (item.documentKind != null) {
                thumb.setImageResource(R.drawable.ic_chat_document)
                thumb.setColorFilter(ContextCompat.getColor(this, R.color.lc_text_secondary))
                thumb.scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(8)
                thumb.setPadding(pad, pad, pad, pad)
            } else {
                // The generic attachment icon is safe before decode and on failure.
                // Native I/O and bitmap allocation never happen in this render loop.
                thumb.setImageResource(R.drawable.ic_chat_attach)
                thumb.setColorFilter(ContextCompat.getColor(this, R.color.lc_text_secondary))
                thumb.scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(8)
                thumb.setPadding(pad, pad, pad, pad)
                thumbnails += PendingThumbnailRequest(thumb, item.localPath)
            }
            val name = if (item.documentKind != null) {
                buildString {
                    append(item.displayName)
                    append(" · ")
                    append(Formatter.formatShortFileSize(this@MainActivity, item.sizeBytes))
                    if (item.estimatedTokens > 0) {
                        append(" · ")
                        append(getString(R.string.chat_attachment_tokens, item.estimatedTokens))
                    }
                }
            } else {
                item.displayName
            }
            chip.findViewById<TextView>(R.id.chat_pending_name).text = name
            chip.findViewById<View>(R.id.chat_pending_remove).apply {
                contentDescription = getString(R.string.chat_remove_attachment)
                setOnClickListener {
                    val latest = viewModel.state.value
                    if (pendingThumbnailBinding.isCurrent(ticket) &&
                        latest.draftToken == snapshot.draftToken &&
                        viewModel.composerDraft.value.token == snapshot.draftToken &&
                        item in latest.pendingAttachments
                    ) {
                        viewModel.removePendingAttachment(item.id)
                    }
                }
            }
            pendingRow.addView(chip)
        }
        if (thumbnails.isEmpty()) return
        val targetPx = dp(40).coerceAtLeast(1)
        val store = (application as LightChatApp).container.attachmentStore
        pendingThumbnailJob = lifecycleScope.launch {
            decodePendingThumbnailBatch(
                requests = thumbnails,
                worker = AttachmentPreviews.worker,
                isCurrent = {
                    val latest = viewModel.state.value
                    pendingThumbnailBinding.isCurrent(ticket) &&
                        latest.draftToken == snapshot.draftToken &&
                        viewModel.composerDraft.value.token == snapshot.draftToken &&
                        latest.pendingAttachments == snapshot.items
                },
                decode = { AttachmentPreviews.decode(store, it.path, targetPx) },
                onDecoded = { request, bitmap ->
                    // All View work runs on the lifecycleScope caller dispatcher.
                    if (bitmap == null) {
                        request.thumb.contentDescription = getString(R.string.chat_thumbnail_unavailable)
                    } else {
                        request.thumb.clearColorFilter()
                        request.thumb.setPadding(0, 0, 0, 0)
                        request.thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                        request.thumb.contentDescription = null
                        request.thumb.setImageBitmap(bitmap)
                    }
                },
                onDiscard = { bitmap -> bitmap.recycle() },
            )
        }
    }

    private fun cancelPendingThumbnails() {
        pendingThumbnailBinding.invalidate()
        pendingThumbnailJob?.cancel()
        pendingThumbnailJob = null
    }

    // ---------------------------------------------------------------------------------
    // Auto-scroll
    // ---------------------------------------------------------------------------------

    /** Pins the bottom of the last message to the bottom of the list after the next layout. */
    private fun schedulePin() {
        val ticket = scrollFollow.requestPin() ?: return
        OneShotPreDrawListener.add(messageList) draw@{
            if (!scrollFollow.consumePin(ticket)) return@draw
            pinToBottomNow()
        }
    }

    private fun scheduleJumpToBottom() {
        val ticket = scrollFollow.requestJump() ?: return
        OneShotPreDrawListener.add(messageList) draw@{
            if (!scrollFollow.consumeJump(ticket)) return@draw
            val count = adapter.itemCount
            if (count == 0) return@draw
            val layoutManager = messageList.layoutManager as? LinearLayoutManager ?: return@draw
            if (layoutManager.findViewByPosition(count - 1) == null) {
                // The end is off screen: move there, then pin once it has been laid out.
                messageList.scrollToPosition(count - 1)
                val pin = scrollFollow.requestPin()
                if (pin != null) {
                    OneShotPreDrawListener.add(messageList) pin@{
                        if (!scrollFollow.consumePin(pin)) return@pin
                        pinToBottomNow()
                    }
                }
            } else {
                pinToBottomNow()
            }
        }
    }

    /**
     * Restores the saved first visible item position/offset on the next layout pass. The
     * adapter already holds the restored data, so a pending LinearLayoutManager scroll is
     * applied together with the first layout instead of flashing the top of the list.
     */
    private fun scheduleRestoreScroll(position: Int, offset: Int) {
        if (position == RecyclerView.NO_POSITION) return
        val count = adapter.itemCount
        if (count == 0) return
        val layoutManager = messageList.layoutManager as? LinearLayoutManager ?: return
        layoutManager.scrollToPositionWithOffset(position.coerceIn(0, count - 1), offset)
    }

    private fun pinToBottomNow() {
        if (!scrollFollow.following) return
        val count = adapter.itemCount
        if (count == 0) return
        val layoutManager = messageList.layoutManager as? LinearLayoutManager ?: return
        val last = layoutManager.findViewByPosition(count - 1)
        if (last == null) {
            if (messageList.canScrollVertically(1)) messageList.scrollToPosition(count - 1)
            return
        }
        val viewportBottom = messageList.height - messageList.paddingBottom
        val overflow = last.bottom - viewportBottom
        if (overflow > 0) {
            messageList.scrollBy(0, overflow)
        }
    }

    // ---------------------------------------------------------------------------------
    // Drawer
    // ---------------------------------------------------------------------------------

    private fun setupDrawer() {
        updateDrawerWidth()

        menuButton.setOnClickListener { openDrawer() }
        findViewById<View>(R.id.chat_drawer_close).setOnClickListener { closeDrawer() }
        drawerScrim.setOnClickListener { closeDrawer() }
        runtimeLimitEntry.setOnClickListener { showRuntimeLimitDialog() }
        // Privacy settings remain reachable while an ordinary turn is preparing or queued,
        // so the user can disable memory reads or revoke a not-yet-sent grant.
        memoryPrivacyEntry.setOnClickListener {
            val latest = viewModel.state.value
            if (!latest.loaded || latest.activeTarget is ChatTarget.Temporary) return@setOnClickListener
            closeDrawer()
            showMemoryPrivacy(latest)
        }
        findViewById<View>(R.id.chat_drawer_new_chat).setOnClickListener {
            closeDrawer()
            newChat()
        }
        temporaryEntry.setOnClickListener {
            if (OrdinaryRunScreenRules.present(viewModel.state.value).enableTemporaryEntry) {
                closeDrawer()
                scrollFollow.followExplicitly()
                viewModel.enterTemporaryChat()
            }
        }
        findViewById<View>(R.id.chat_drawer_settings).setOnClickListener {
            closeDrawer()
            openSettings()
        }
    }

    /**
     * The drawer is sized from the actual content width left after root padding / system
     * bars, so landscape, split screen and side navigation cannot push it off screen.
     */
    private fun updateDrawerWidth() {
        val available = if (root.width > 0) {
            root.width - root.paddingLeft - root.paddingRight
        } else {
            0
        }
        val width = if (available > 0) {
            val minimum = minOf(dp(200), available)
            val maxWithMargin = (available - dp(48)).coerceAtLeast(minimum)
            minOf(dp(320), maxWithMargin)
        } else {
            // Provisional until the first layout pass; recomputed from the real width below.
            dp(280)
        }
        if (width <= 0) return
        if (width != drawerWidthPx) {
            drawerWidthPx = width
            val params = drawerPanel.layoutParams
            if (params != null && params.width != width) {
                params.width = width
                drawerPanel.layoutParams = params
            }
        }
        if (!drawerOpen) drawerPanel.translationX = -drawerWidthPx.toFloat()
    }

    private fun openDrawer() {
        if (drawerOpen) return
        hideKeyboard()
        updateDrawerWidth()
        drawerOpen = true
        stopUiTicker()
        renderWaiting(viewModel.state.value)
        backCallback.isEnabled = true
        mainContent.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        drawerOverlay.visibility = View.VISIBLE
        drawerOverlay.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        drawerPanel.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        ViewCompat.setAccessibilityPaneTitle(drawerPanel, getString(R.string.chat_history_title))
        drawerPanel.translationX = -drawerWidthPx.toFloat()
        drawerScrim.alpha = 0f
        drawerPanel.animate()
            .translationX(0f)
            .setDuration(DRAWER_ANIM_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
        drawerScrim.animate().alpha(1f).setDuration(DRAWER_ANIM_MS).start()
        drawerTitle.post {
            if (!drawerOpen) return@post
            val focusTarget = when {
                drawerTitle.requestFocus() -> drawerTitle
                drawerPanel.requestFocus() -> drawerPanel
                else -> null
            }
            focusTarget?.performAccessibilityAction(
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                null,
            )
        }
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        renderWaiting(viewModel.state.value)
        scheduleUiTicker()
        backCallback.isEnabled = viewModel.state.value.activeTarget is ChatTarget.Temporary
        // Restore the main content immediately: the close animation may be interrupted by
        // an activity transition (Settings / new chat), and hidden accessibility would stick.
        mainContent.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        drawerScrim.animate().alpha(0f).setDuration(DRAWER_CLOSE_ANIM_MS).start()
        drawerPanel.animate()
            .translationX(-drawerWidthPx.toFloat())
            .setDuration(DRAWER_CLOSE_ANIM_MS)
            .withEndAction {
                if (!drawerOpen) drawerOverlay.visibility = View.GONE
            }
            .start()
        menuButton.post {
            if (!drawerOpen) {
                menuButton.requestFocus()
                menuButton.performAccessibilityAction(
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            }
        }
    }

    private fun showRuntimeLimitDialog() {
        val initial = viewModel.state.value
        if (!OrdinaryRunScreenRules.canSetRuntimeLimit(initial, initial.ordinaryRunLimit)) return
        var selected = initial.ordinaryRunLimit
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }
        content.addView(TextView(this).apply {
            setText(R.string.chat_run_limit_hint)
            setTextColor(getColor(R.color.lc_text_secondary))
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        })
        val group = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        for (limit in ConversationRunRegistry.MIN_LIMIT..ConversationRunRegistry.MAX_LIMIT) {
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = limit.toString()
                isChecked = limit == selected
                setOnClickListener { selected = limit }
            }, RadioGroup.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        content.addView(group)
        val scroll = ScrollView(this).apply { addView(content) }
        PressAlertDialogBuilder(this)
            .setTitle(R.string.chat_run_limit_title)
            .setView(scroll)
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.chat_run_limit_apply) { _, _ ->
                val latest = viewModel.state.value
                if (OrdinaryRunScreenRules.canSetRuntimeLimit(latest, selected)) {
                    viewModel.setConversationRunLimit(selected)
                }
            }
            .show()
    }

    private fun confirmTemporaryDeparture(action: () -> Unit) {
        val temporary = viewModel.state.value.activeTarget as? ChatTarget.Temporary
        if (temporary == null) {
            action()
            return
        }
        PressAlertDialogBuilder(this)
            .setTitle(R.string.chat_temporary_end_title)
            .setMessage(R.string.chat_temporary_end_confirm)
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.chat_temporary_end_description) { _, _ ->
                if (ChatScreenRules.confirmedExit(temporary, viewModel.state.value.activeTarget)) action()
            }
            .show()
    }

    private fun endTemporaryChat() {
        val target = viewModel.state.value.activeTarget as? ChatTarget.Temporary ?: return
        confirmTemporaryDeparture { viewModel.closeTemporaryChat(target) }
    }

    private fun newChat() {
        confirmTemporaryDeparture {
            scrollFollow.followExplicitly()
            viewModel.newConversation()
        }
    }

    // ---------------------------------------------------------------------------------
    // Composer and top bar listeners
    // ---------------------------------------------------------------------------------

    private fun setupComposer() {
        // The ViewModel/SavedStateHandle owns text. Android's parallel EditText restore
        // could otherwise resurrect a draft that was accepted during Activity recreation.
        input.isSaveEnabled = false
        input.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                composerCollapse.userFocused()
                renderComposerCollapse(viewModel.state.value)
            }
        }
        renderDraft(viewModel.composerDraft.value)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val token = renderedComposerToken
                if (!renderingDraft &&
                    ChatScreenRules.acceptsComposerToken(token, viewModel.composerDraft.value.token)
                ) {
                    viewModel.updateComposerText(s?.toString().orEmpty(), token)
                }
                updateComposer(currentState)
            }
        })
        sendButton.setOnClickListener { sendCurrentInput() }
        stopButton.setOnClickListener {
            val rendered = currentState
            val latest = viewModel.state.value
            val scope = OrdinaryRunScreenRules.stopScope(rendered, latest) ?: return@setOnClickListener
            waitingMotion.stopped(ChatWaitingRules.present(latest))
            val firstDraftAttemptId = scope.firstDraftAttemptId
            if (firstDraftAttemptId != null) viewModel.cancelFirstDraft(firstDraftAttemptId)
            else viewModel.stop(scope.target, scope.run)
            renderWaiting(viewModel.state.value)
        }
        attachButton.setOnClickListener {
            val token = currentState.draftToken
            val latest = viewModel.state.value
            if (!OrdinaryRunScreenRules.present(currentState).composerBusy &&
                !OrdinaryRunScreenRules.present(latest).composerBusy && latest.canImportAttachments &&
                currentState.canImportAttachments && token != null && token == renderedComposerToken &&
                ChatScreenRules.acceptsComposerToken(token, viewModel.composerDraft.value.token) &&
                currentState.pendingAttachments.size < AttachmentLimits.MAX_PENDING_IMAGES
            ) {
                pickerDraftToken = token
                pickAttachment.launch(attachmentMimeTypes)
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCurrentInput()
                true
            } else {
                false
            }
        }
    }

    private fun setupListeners() {
        findViewById<View>(R.id.chat_new_button).setOnClickListener { newChat() }
        temporaryEnd.setOnClickListener { endTemporaryChat() }
        findViewById<View>(R.id.chat_settings_button).setOnClickListener { openSettings() }
        optionsRow.setOnClickListener { showChatOptionsDialog() }
        modelPicker.setOnClickListener { if (optionsRow.isEnabled) optionsRow.performClick() }
        thinkingButton.setOnClickListener { showThinkingDialog() }
        usageToggle.setOnClickListener {
            val latest = viewModel.state.value
            val key = usageOwner(currentState)
            if (latest.loaded && latest.contextUsage != null && usageOwner(latest) == key) {
                conversationDetails.toggle(key, true)
                renderUsage(latest)
            }
        }
        findViewById<View>(R.id.chat_banner_close).setOnClickListener { viewModel.dismissMessage() }

        val starter = View.OnClickListener { view ->
            val text = (view as? TextView)?.text?.toString().orEmpty()
            if (text.isNotEmpty()) {
                input.setText(text)
                input.setSelection(input.text.length)
                showKeyboard()
            }
        }
        findViewById<View>(R.id.chat_starter_1).setOnClickListener(starter)
        findViewById<View>(R.id.chat_starter_2).setOnClickListener(starter)
        findViewById<View>(R.id.chat_starter_3).setOnClickListener(starter)
    }

    private fun renderDraft(draft: ComposerDraft) {
        // Do not clobber a newer edit with a snapshot queued before it.
        if (draft != viewModel.composerDraft.value) return
        val ownerChanged = renderedComposerToken != draft.token
        renderedComposerToken = draft.token
        if (input.text?.toString().orEmpty() == draft.text) {
            if (ownerChanged) updateComposer(currentState)
            return
        }
        renderingDraft = true
        try {
            input.setText(draft.text)
            input.setSelection(input.text.length)
        } finally {
            renderingDraft = false
        }
        updateComposer(currentState)
    }

    private fun sendCurrentInput() {
        val actionNanos = System.nanoTime()
        val token = renderedComposerToken ?: return
        val latest = viewModel.state.value
        // The IME send action follows the same live authority as the visible button.
        if (token != currentState.draftToken || token != latest.draftToken ||
            latest.activeTarget != currentState.activeTarget ||
            OrdinaryRunScreenRules.present(currentState).composerBusy ||
            OrdinaryRunScreenRules.present(latest).composerBusy ||
            currentState.generationSaving || latest.generationSaving ||
            !ChatScreenRules.acceptsComposerToken(token, viewModel.composerDraft.value.token)
        ) return
        val text = input.text?.toString().orEmpty()
        if (text.isBlank() && currentState.pendingAttachments.isEmpty()) return
        val attemptedDraft = viewModel.composerDraft.value
        val scope = ComposerCollapseScope(latest.activeTarget, token, attemptedDraft.revision)
        // An accepted asynchronous launch is not a durable receipt. Text clears only
        // when the matching user message/attachments transaction has committed.
        val accepted = viewModel.send(token, currentState.pendingAttachments.map { it.id }, actionNanos)
        if (!accepted) return
        scrollFollow.followExplicitly()
        // Only the synchronous accepted action may dismiss the displayed input.
        // Never clear text here, and never later hide a new draft's keyboard.
        val stillDisplayed = renderedComposerToken == token &&
            currentState.activeTarget == scope.target && input.text?.toString().orEmpty() == text
        if (composerCollapse.acknowledged(accepted, scope, stillDisplayed)) {
            hideKeyboard()
            input.clearFocus()
            root.isFocusableInTouchMode = true
            root.requestFocus()
        }
        renderComposerCollapse(viewModel.state.value)
        renderWaiting(viewModel.state.value)
        scheduleUiTicker()
    }

    private fun showKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        input.requestFocus()
        imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun openSearchSettings() {
        startActivity(Intent(this, SearchSettingsActivity::class.java))
    }

    private fun thinkingLevelLabel(level: ThinkingLevel): String = getString(
        when (level) {
            ThinkingLevel.AUTO -> R.string.chat_thinking_not_set
            ThinkingLevel.LOW -> R.string.chat_thinking_mode_low
            ThinkingLevel.MEDIUM -> R.string.chat_thinking_mode_medium
            ThinkingLevel.HIGH -> R.string.chat_thinking_mode_high
            ThinkingLevel.POWER -> R.string.chat_thinking_mode_power
        },
    )

    private fun searchModeLabel(mode: SearchMode): String = getString(
        when (mode) {
            SearchMode.AUTO -> R.string.chat_search_mode_auto
            SearchMode.ON -> R.string.chat_search_mode_on
            SearchMode.OFF -> R.string.chat_search_mode_off
        },
    )

    private fun chatOptionsSummary(state: ChatUiState, model: String): String {
        val search = if (state.searching) {
            getString(R.string.chat_search_mode_searching)
        } else {
            searchModeLabel(state.searchMode)
        }
        return getString(
            R.string.chat_options_summary,
            model,
            search,
        )
    }

    private fun selectedModelInfo(state: ChatUiState): com.lightchat.app.model.ModelInfo? {
        val profileId = state.selectedProfileId ?: return null
        val modelId = state.selectedModelId ?: return null
        return state.modelsByProfile[profileId]?.firstOrNull { it.modelId == modelId }
    }

    /** Unknown capability stays available; only an explicit "no reasoning" greys out. */
    private fun thinkingSupported(state: ChatUiState): Boolean {
        val model = selectedModelInfo(state) ?: return false
        return model.capabilities().reasoning != false
    }

    private fun renderThinkingButton(state: ChatUiState) {
        val level = state.thinkingLevel
        thinkingButton.contentDescription = when {
            selectedModelInfo(state) == null -> getString(R.string.chat_thinking_no_model_short)
            !thinkingSupported(state) -> getString(R.string.chat_thinking_unsupported_short)
            else -> getString(R.string.chat_thinking_button_cd, thinkingLevelLabel(level))
        }
    }

    private fun showThinkingDialog() {
        val latest = viewModel.state.value
        if (latest.generationSaving) return
        val hasModel = selectedModelInfo(latest) != null
        val supported = hasModel && thinkingSupported(latest)
        val legacy = latest.thinkingLevel == ThinkingLevel.AUTO
        val initial = if (legacy) ThinkingLevel.LOW else latest.thinkingLevel
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(18))
        }
        val handle = View(this).apply {
            background = GradientDrawable().apply {
                setColor(getColor(R.color.lc_text_secondary))
                cornerRadius = dp(2).toFloat()
            }
            alpha = 0.28f
        }
        content.addView(
            handle,
            LinearLayout.LayoutParams(dp(32), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        val titleView = TextView(this).apply {
            text = getString(R.string.chat_thinking_picker_title)
            textSize = 16f
            setTextColor(getColor(R.color.lc_text))
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
        }
        content.addView(
            titleView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10) },
        )

        val hintView = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.lc_text_secondary))
            includeFontPadding = false
            text = getString(when {
                !hasModel -> R.string.chat_thinking_no_model_hint
                !supported -> R.string.chat_thinking_unsupported_hint
                else -> R.string.chat_thinking_dialog_hint
            })
        }
        content.addView(
            hintView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(3) },
        )

        val slider = ThinkingLevelSlider(this).apply {
            level = initial
            this.supported = supported
        }
        content.addView(
            slider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(12) },
        )

        val legacyView = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.lc_text_secondary))
            includeFontPadding = false
            text = getString(R.string.chat_thinking_legacy_hint)
            visibility = if (legacy && supported) View.VISIBLE else View.GONE
        }
        content.addView(
            legacyView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6) },
        )

        val description = TextSwitcher(this).apply {
            setFactory {
                TextView(this@MainActivity).apply {
                    textSize = 13f
                    setTextColor(getColor(R.color.lc_text_secondary))
                    includeFontPadding = false
                    gravity = Gravity.START
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    )
                }
            }
            setInAnimation(AnimationUtils.loadAnimation(this@MainActivity, R.anim.fade_in_fast))
            setOutAnimation(AnimationUtils.loadAnimation(this@MainActivity, R.anim.fade_out_fast))
            setMinimumHeight(dp(20))
            visibility = if (supported) View.VISIBLE else View.GONE
        }
        content.addView(
            description,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6) },
        )

        var currentDescription: String? = null
        fun descriptionText(level: ThinkingLevel): String {
            if (!supported) return ""
            return getString(when (level) {
                ThinkingLevel.LOW -> R.string.chat_thinking_low_desc
                ThinkingLevel.MEDIUM -> R.string.chat_thinking_medium_desc
                ThinkingLevel.HIGH -> R.string.chat_thinking_high_desc
                ThinkingLevel.POWER -> R.string.chat_thinking_power_desc
                else -> R.string.chat_thinking_low_desc
            })
        }

        fun describe(level: ThinkingLevel) {
            val nextText = descriptionText(level)
            slider.contentDescription = if (supported) {
                getString(R.string.chat_thinking_button_cd, thinkingLevelLabel(level))
            } else {
                getString(
                    if (!hasModel) R.string.chat_thinking_no_model_short
                    else R.string.chat_thinking_unsupported_short,
                )
            }
            if (nextText != currentDescription) {
                currentDescription = nextText
                description.setText(nextText)
            }
        }

        fun apply(choice: ThinkingLevel) {
            if (!supported) return
            if (viewModel.state.value.thinkingLevel != choice) {
                viewModel.setThinkingLevel(choice)
            }
            legacyView.visibility = View.GONE
        }

        describe(initial)
        slider.onLevelChange = { choice ->
            apply(choice)
            describe(choice)
        }
        // Tapping the thumb (or the initial LOW on a legacy conversation) selects
        // the current stop without moving it; this makes that choice explicit.
        slider.setOnClickListener {
            if (!supported) return@setOnClickListener
            apply(slider.level)
            describe(slider.level)
        }

        val dialog = PressAlertDialogBuilder(this, R.style.ThemeOverlay_LightChat_ThinkingSheet)
            .setView(content)
            .create()
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        // Window geometry is applied before show() so the sheet never appears at the
        // centre first and then jumps to the bottom.
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            setBackgroundDrawable(ContextCompat.getDrawable(this@MainActivity, R.drawable.chat_bg_model_sheet))
            setLayout(
                ChatOptionsSheetRules.sheetWidthPx(this@MainActivity.resources.displayMetrics.widthPixels, dp(560)),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setDimAmount(if (night) 0.55f else 0.28f)
        }
        dialog.show()
        installSheetSwipeDismiss(dialog, content)
    }

    private fun installSheetSwipeDismiss(dialog: AlertDialog, sheet: View) {
        val decor = dialog.window?.decorView ?: sheet
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val threshold = dp(72).toFloat()
        sheet.setOnTouchListener(object : View.OnTouchListener {
            private var startY = 0f
            private var dragging = false
            private var thresholdHaptic = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startY = event.rawY
                        dragging = false
                        thresholdHaptic = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = event.rawY - startY
                        if (!dragging && abs(dy) > slop) dragging = true
                        if (dragging) {
                            decor.translationY = dy.coerceAtLeast(0f)
                            if (decor.translationY > threshold && !thresholdHaptic) {
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                thresholdHaptic = true
                            } else if (decor.translationY < threshold * 0.5f) {
                                thresholdHaptic = false
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (decor.translationY > threshold) {
                            dialog.dismiss()
                        } else {
                            decor.animate().translationY(0f).setDuration(200)
                                .setInterpolator(DecelerateInterpolator()).start()
                        }
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        decor.animate().translationY(0f).setDuration(200)
                            .setInterpolator(DecelerateInterpolator()).start()
                        return true
                    }
                }
                return false
            }
        })
    }

    // ---------------------------------------------------------------------------------
    // Unified model / search picker
    // ---------------------------------------------------------------------------------

    private fun showMemoryPrivacy(latest: ChatUiState, onClosed: (() -> Unit)? = null) {
        MemoryPrivacyDialog.show(
            this, latest, { viewModel.state.value },
            (application as LightChatApp).container.memoryPrivacy,
            states = viewModel.state,
            onClosed = onClosed,
            openProposals = {
                val visible = viewModel.state.value
                if (visible.loaded && visible.activeTarget !is ChatTarget.Temporary) {
                    MemoryProposalReviewDialog.show(
                        this, (application as LightChatApp).container.memoryProposals,
                        conversationTitle = { id ->
                            viewModel.state.value.conversations.firstOrNull { it.id == id }?.title
                        },
                    )
                }
            },
        )
    }

    private fun showChatOptionsDialog() {
        val latest = viewModel.state.value
        val scope = ChatOptionsSheetRules.capture(currentState) ?: return
        if (latest.generationSaving || !ChatOptionsSheetRules.isCurrent(scope, latest)) return
        val state = latest
        val canChangeVision = screenMode(state).allowHistoryManagement
        fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            clipToPadding = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(12))
        }
        var sheetDialog: AlertDialog? = null
        val saveInteraction = ChatOptionsSaveInteraction()
        content.addView(TextView(this).apply {
            setText(R.string.chat_sheet_instant_choices)
            setTextColor(getColor(R.color.lc_text_secondary))
            textSize = 13f
            setPadding(dp(4), 0, dp(4), dp(8))
        })

        fun sectionTitle(text: String) {
            content.addView(
                TextView(this).apply {
                    this.text = text
                    setTextAppearance(R.style.TextAppearance_LightChat_Section)
                    setTextColor(getColor(R.color.lc_text_secondary))
                    setPadding(0, dp(14), 0, dp(4))
                },
            )
        }

        fun addChoices(choices: List<Pair<String, () -> Unit>>, selected: Int): RadioGroup {
            val group = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
            choices.forEachIndexed { index, (label, action) ->
                val radio = RadioButton(this).apply {
                    id = View.generateViewId()
                    text = label
                    textSize = 16f
                    setTextColor(getColor(R.color.lc_text))
                    buttonDrawable = null
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.chat_model_check_selector, 0)
                    compoundDrawablePadding = dp(12)
                    minHeight = dp(48)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    setBackgroundResource(R.drawable.chat_bg_sheet_row)
                    isChecked = index == selected
                    setOnClickListener {
                        if (saveInteraction.pending) return@setOnClickListener
                        val now = viewModel.state.value
                        if (ChatOptionsSheetRules.isCurrent(scope, now)) action()
                        else sheetDialog?.dismiss()
                    }
                }
                group.addView(
                    radio,
                    RadioGroup.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            content.addView(group)
            return group
        }

        sectionTitle(getString(R.string.chat_model_label))
        val models = ArrayList<Triple<String, String, String>>()
        val multiProfile = state.profiles.size > 1
        for (profile in state.profiles) {
            for (model in state.modelsByProfile[profile.id].orEmpty()) {
                val baseName = model.displayName?.takeIf { it.isNotBlank() } ?: model.modelId
                val name = if (!ModelCapabilityGate.defaultImageSupport(model.capabilities())) {
                    baseName + getString(R.string.chat_model_no_image_suffix)
                } else {
                    baseName
                }
                val label =
                    if (multiProfile) {
                        getString(
                            R.string.chat_model_picker_entry,
                            profile.name.takeIf { it.isNotBlank() } ?: profile.id,
                            name,
                        )
                    } else {
                        name
                    }
                models.add(Triple(profile.id, model.modelId, label))
            }
        }
        var requestedModel: ChatOptionsModelKey? = ChatOptionsSheetRules.selectedModel(state)
        var visionDirty = false
        var visionCheckBox: CheckBox? = null
        var updatingVision = false
        var selectedRow: View? = null
        if (models.isEmpty()) {
            content.addView(
                TextView(this).apply {
                    text = getString(R.string.chat_no_model_message)
                    setTextColor(getColor(R.color.lc_text))
                    textSize = 14f
                    setPadding(0, dp(8), 0, dp(8))
                },
            )
        } else {
            val selectedModel = models.indexOfFirst {
                it.first == state.selectedProfileId && it.second == state.selectedModelId
            }
            val initialModel = state.selectedProfileId?.let { profileId ->
                state.modelsByProfile[profileId].orEmpty()
                    .firstOrNull { it.modelId == state.selectedModelId }
            }
            val checkBox = CheckBox(this).apply {
                text = getString(R.string.chat_model_vision_label)
                textSize = 15f
                setPadding(0, dp(6), 0, dp(2))
                isChecked = ModelCapabilityGate.defaultImageSupport(initialModel?.capabilities())
                setOnCheckedChangeListener { _, _ ->
                    if (!updatingVision) visionDirty = true
                }
            }
            if (canChangeVision) visionCheckBox = checkBox
            val modelGroup = addChoices(
                models.map { model ->
                    model.third to {
                        requestedModel = ChatOptionsModelKey(model.first, model.second)
                        viewModel.selectModel(model.first, model.second)
                        val picked = state.modelsByProfile[model.first].orEmpty()
                            .firstOrNull { it.modelId == model.second }
                        updatingVision = true
                        checkBox.isChecked =
                            ModelCapabilityGate.defaultImageSupport(picked?.capabilities())
                        updatingVision = false
                        visionDirty = false
                    }
                },
                selectedModel,
            )
            if (selectedModel >= 0) selectedRow = modelGroup.getChildAt(selectedModel)
        }

        sectionTitle(getString(R.string.chat_search_label))
        val modes = listOf(SearchMode.AUTO, SearchMode.ON, SearchMode.OFF)
        addChoices(
            modes.map { mode -> searchModeLabel(mode) to { viewModel.setSearchMode(mode) } },
            modes.indexOf(state.searchMode),
        )

        if (state.activeTarget !is ChatTarget.Temporary) {
            val privacy = (application as LightChatApp).container.memoryPrivacy
            val memoryRow = TextView(this).apply {
                setTextColor(getColor(R.color.lc_control))
                textSize = 15f
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setBackgroundResource(R.drawable.chat_bg_sheet_row)
                isFocusable = true
            }
            fun refreshMemoryChoice() {
                val now = viewModel.state.value
                if (!ChatOptionsSheetRules.isCurrent(scope, now)) return
                val configured = when (val target = now.activeTarget) {
                    is ChatTarget.Persisted -> privacy.conversationToolsEnabled(target.id)
                    is ChatTarget.Temporary -> false
                    null -> privacy.draftToolsEnabled(now.draftToken.orEmpty())
                }
                memoryRow.setText(if (configured) R.string.memory_tools_short_on else R.string.memory_tools_short_off)
            }
            refreshMemoryChoice()
            memoryRow.setOnClickListener {
                if (saveInteraction.pending) return@setOnClickListener
                val now = viewModel.state.value
                if (ChatOptionsSheetRules.isCurrent(scope, now) && now.activeTarget !is ChatTarget.Temporary) {
                    showMemoryPrivacy(now) { if (sheetDialog?.isShowing == true) refreshMemoryChoice() }
                } else sheetDialog?.dismiss()
            }
            content.addView(memoryRow)
        }

        val advancedPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val advancedChoices = TechnicalDetailsExpansion<String>(maxExpanded = 1)
        val advancedToggle = TextView(this).apply {
            setText(R.string.chat_sheet_advanced_show)
            setTextColor(getColor(R.color.lc_control))
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setBackgroundResource(R.drawable.chat_bg_model_pill)
            isFocusable = true
            setOnClickListener {
                val expanded = advancedChoices.toggle("advanced", true)
                advancedPanel.visibility = if (expanded) View.VISIBLE else View.GONE
                setText(if (expanded) R.string.chat_sheet_advanced_hide else R.string.chat_sheet_advanced_show)
            }
        }
        content.addView(advancedToggle, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) })
        content.addView(advancedPanel)
        visionCheckBox?.let { advancedPanel.addView(it) }
        fun formatDecimal(value: Double?): String =
            value?.takeIf { it.isFinite() }?.toString()?.removeSuffix(".0").orEmpty()

        fun addGenerationField(
            labelRes: Int,
            hintRes: Int,
            initial: String,
            inputType: Int,
        ): EditText {
            val block = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            block.addView(
                TextView(this).apply {
                    text = getString(labelRes)
                    setTextColor(getColor(R.color.lc_text))
                    textSize = 14f
                    setPadding(0, dp(10), 0, 0)
                },
            )
            val field = EditText(this).apply {
                hint = getString(hintRes)
                this.inputType = inputType
                setSingleLine(true)
                textSize = 14f
                setTextColor(getColor(R.color.lc_text))
                setHintTextColor(getColor(R.color.lc_text_secondary))
                setText(initial)
            }
            block.addView(field)
            advancedPanel.addView(
                block,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            return field
        }

        val decimalInputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val integerInputType = InputType.TYPE_CLASS_NUMBER
        val generation = state.generationParams
        val temperatureField = addGenerationField(
            R.string.chat_generation_temperature_label,
            R.string.chat_generation_default_hint,
            formatDecimal(generation.temperature),
            decimalInputType,
        )
        val topPField = addGenerationField(
            R.string.chat_generation_top_p_label,
            R.string.chat_generation_default_hint,
            formatDecimal(generation.topP),
            decimalInputType,
        )
        val maxOutputTokensField = addGenerationField(
            R.string.chat_generation_max_output_tokens_label,
            R.string.chat_generation_default_hint,
            generation.maxOutputTokens?.toString().orEmpty(),
            integerInputType,
        )
        val contextLimitField = addGenerationField(
            R.string.chat_generation_context_limit_label,
            R.string.chat_generation_auto_hint,
            generation.contextLimit?.toString().orEmpty(),
            integerInputType,
        )
        val maxMessagesField = addGenerationField(
            R.string.chat_generation_max_messages_label,
            R.string.chat_generation_auto_hint,
            generation.maxMessages?.toString().orEmpty(),
            integerInputType,
        )

        scroll.addView(content)
        val dialog = PressAlertDialogBuilder(this, R.style.ThemeOverlay_LightChat_ModelSheet)
            .setTitle(R.string.chat_model_picker_title)
            .setView(scroll)
            .setNeutralButton(R.string.chat_sheet_manage_models) { _, _ -> openSettings() }
            .setNegativeButton(R.string.common_close, null)
            .setPositiveButton(R.string.common_save, null)
            .create()
        sheetDialog = dialog
        dialog.setOnDismissListener { saveInteraction.closed() }
        dialog.setOnShowListener {
            val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            dialog.window?.apply {
                setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                setBackgroundDrawable(ContextCompat.getDrawable(this@MainActivity, R.drawable.chat_bg_model_sheet))
                setLayout(
                    ChatOptionsSheetRules.sheetWidthPx(this@MainActivity.resources.displayMetrics.widthPixels, dp(560)),
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                setDimAmount(if (night) 0.55f else 0.28f)
            }
            dialog.findViewById<View>(androidx.appcompat.R.id.alertTitle)?.let {
                installSheetSwipeDismiss(dialog, it)
            }
            selectedRow?.let { row ->
                scroll.post {
                    val rowTop = row.top + ((row.parent as? View)?.top ?: 0)
                    val visibleBottom = scroll.scrollY + scroll.height
                    if (rowTop < scroll.scrollY || rowTop + row.height > visibleBottom) {
                        scroll.smoothScrollTo(0, (rowTop - dp(8)).coerceAtLeast(0))
                    }
                }
            }
            val disabledForSave = ArrayList<Pair<View, Boolean>>()
            fun setSavePending(saving: Boolean) {
                val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                saveButton.isEnabled = !saving
                saveButton.setText(if (saving) R.string.chat_generation_saving else R.string.common_save)
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = !saving
                if (saving) {
                    fun disableChildren(parent: ViewGroup) {
                        for (index in 0 until parent.childCount) {
                            val child = parent.getChildAt(index)
                            disabledForSave.add(child to child.isEnabled)
                            child.isEnabled = false
                            if (child is ViewGroup) disableChildren(child)
                        }
                    }
                    disableChildren(content)
                } else {
                    disabledForSave.forEach { (view, wasEnabled) -> view.isEnabled = wasEnabled }
                    disabledForSave.clear()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (saveInteraction.pending) return@setOnClickListener
                val now = viewModel.state.value
                if (!ChatOptionsSheetRules.isCurrent(scope, now)) {
                    dialog.dismiss()
                    return@setOnClickListener
                }
                val intended = requestedModel
                if (ChatOptionsSheetRules.selectedModel(now) != intended) {
                    Toast.makeText(this, R.string.chat_model_selection_pending, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                var invalid = false

                fun parseDecimal(field: EditText, min: Double, max: Double, errorRes: Int): Double? {
                    if (invalid) return null
                    val raw = field.text?.toString()?.trim().orEmpty()
                    if (raw.isEmpty()) return null
                    val value = raw.toDoubleOrNull()
                    if (value == null || !value.isFinite() || value < min || value > max) {
                        invalid = true
                        Toast.makeText(this, errorRes, Toast.LENGTH_SHORT).show()
                        return null
                    }
                    return value
                }

                fun parsePositiveInt(field: EditText, errorRes: Int): Int? {
                    if (invalid) return null
                    val raw = field.text?.toString()?.trim().orEmpty()
                    if (raw.isEmpty()) return null
                    val value = raw.toIntOrNull()
                    if (value == null || value <= 0 || value > MAX_GENERATION_PARAM) {
                        invalid = true
                        Toast.makeText(this, errorRes, Toast.LENGTH_SHORT).show()
                        return null
                    }
                    return value
                }

                val params = GenerationParams(
                    temperature = parseDecimal(
                        temperatureField, 0.0, 2.0,
                        R.string.chat_generation_invalid_temperature,
                    ),
                    topP = parseDecimal(
                        topPField, 0.0, 1.0,
                        R.string.chat_generation_invalid_top_p,
                    ),
                    maxOutputTokens = parsePositiveInt(
                        maxOutputTokensField,
                        R.string.chat_generation_invalid_max_output_tokens,
                    ),
                    contextLimit = parsePositiveInt(
                        contextLimitField,
                        R.string.chat_generation_invalid_context_limit,
                    ),
                    maxMessages = parsePositiveInt(
                        maxMessagesField,
                        R.string.chat_generation_invalid_max_messages,
                    ),
                )
                if (invalid) return@setOnClickListener
                val checkBox = visionCheckBox
                if (canChangeVision && visionDirty && checkBox != null &&
                    !ChatOptionsSheetRules.canApplyVision(scope, intended, viewModel.state.value)) {
                    Toast.makeText(this, R.string.chat_model_selection_pending, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val submission = saveInteraction.begin() ?: return@setOnClickListener
                setSavePending(true)
                fun settle(success: Boolean) {
                    val actual = viewModel.state.value
                    val current = ChatOptionsSheetRules.isCurrent(scope, actual) &&
                        ChatOptionsSheetRules.selectedModel(actual) == intended
                    val effect = saveInteraction.settle(submission.ticket, success, current)
                    if (!dialog.isShowing || isDestroyed || isFinishing) return
                    when (effect) {
                        SaveSheetEffect.DISMISS_CONFIRMED -> {
                            if (canChangeVision && visionDirty && checkBox != null &&
                                ChatOptionsSheetRules.canApplyVision(scope, intended, actual)) {
                                viewModel.setSelectedModelVision(checkBox.isChecked)
                            }
                            dialog.dismiss()
                        }
                        SaveSheetEffect.DISMISS_STALE -> dialog.dismiss()
                        SaveSheetEffect.RETAIN_FAILURE -> {
                            setSavePending(false)
                            val message = actual.notice?.takeIf {
                                it.kind == com.lightchat.app.ui.chat.NoticeKind.ERROR
                            }?.message ?: getString(R.string.chat_generation_save_failed)
                            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                        }
                        SaveSheetEffect.WAIT, SaveSheetEffect.IGNORE -> Unit
                    }
                }
                // Draft/TEMP saves may acknowledge synchronously; the sheet is
                // already pending before the call, and late/duplicate callbacks
                // cannot dismiss another sheet or apply obsolete model settings.
                if (!viewModel.saveGenerationParams(scope, intended, params, ::settle)) settle(false)
            }
        }
        dialog.show()
    }

    // ---------------------------------------------------------------------------------
    // Message actions (ChatAdapter.Callbacks)
    // ---------------------------------------------------------------------------------

    private fun currentMessage(target: ChatTarget?, messageId: String): MessageNode? {
        val latest = viewModel.state.value
        if (latest.activeTarget != target) return null
        return latest.messages.firstOrNull { it.id == messageId }
    }

    override fun onCopyClicked(target: ChatTarget?, message: MessageNode) {
        val live = currentMessage(target, message.id) ?: return
        if (live.content.isEmpty()) return
        if (live.content.length > REASONING_WHOLE_COPY_CHARS) {
            onReadReceivedText(target, live, reasoning = false)
            return
        }
        val text = if (live.role == Role.ASSISTANT) {
            ToolMarkupFilter.historical(live.content) { getString(R.string.chat_tool_text_without_answer) }
        } else live.content
        copyReceivedText(target, text)
    }

    override fun onReadReceivedText(target: ChatTarget?, message: MessageNode, reasoning: Boolean) {
        val live = currentMessage(target, message.id) ?: return
        val raw = if (reasoning) live.reasoningContent.orEmpty() else live.content
        if (raw.isEmpty()) return
        receivedReader?.close()
        val owner = MessageHolderKey(target, live.id)
        receivedReader = ChatReceivedTextReader(
            host = this,
            owner = owner,
            raw = raw,
            reasoning = reasoning,
            live = viewModel.state.value.streamingMessageId == live.id,
            terminalIncomplete = live.status == MessageStatus.INTERRUPTED ||
                live.status == MessageStatus.FAILED || live.status == MessageStatus.CANCELLED,
            ownerCurrent = { currentMessage(owner.target, owner.messageId) != null },
            copyText = { text ->
                if (currentMessage(owner.target, owner.messageId) != null) copyReceivedText(owner.target, text)
            },
        )
    }

    private fun copyReceivedText(target: ChatTarget?, text: String) {
        if (text.isEmpty() || text.length > REASONING_WHOLE_COPY_CHARS) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            Toast.makeText(this, R.string.chat_received_copy_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val clip = ClipData.newPlainText(getString(R.string.chat_clip_label), text)
        if (target is ChatTarget.Temporary && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // This signals sensitive content to the OS; explicit copy still
            // places text on the device clipboard, as disclosed in the UI.
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        try {
            clipboard.setPrimaryClip(clip)
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.chat_received_copy_failed, Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(
            this,
            if (target is ChatTarget.Temporary) R.string.chat_temporary_copied else R.string.chat_copied,
            Toast.LENGTH_SHORT,
        ).show()
    }

    override fun onRegenerateClicked(target: ChatTarget?, message: MessageNode) {
        val actionNanos = System.nanoTime()
        if (currentMessage(target, message.id) == null) return
        scrollFollow.followExplicitly()
        viewModel.regenerate(message.id, actionNanos)
    }

    override fun onEditClicked(target: ChatTarget?, message: MessageNode) {
        val live = currentMessage(target, message.id) ?: return
        showEditMessageDialog(target, live)
    }

    override fun onBranchClicked(target: ChatTarget?, messageId: String, siblingId: String) {
        if (currentMessage(target, messageId) == null) return
        if (viewModel.state.value.allMessages.none { it.id == siblingId }) return
        scrollFollow.followExplicitly()
        viewModel.switchBranch(messageId, siblingId)
    }

    override fun canObservePresentation(target: ChatTarget?, message: MessageNode): Boolean {
        if (drawerOpen || drawerOverlay.visibility == View.VISIBLE || !window.decorView.hasWindowFocus() ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val latest = viewModel.state.value
        if (!latest.streaming || latest.activeTarget != target || latest.streamingMessageId != message.id ||
            OrdinaryRunScreenRules.present(latest).stopControl == RunStopControl.CANCELLING) return false
        val visible = latest.messages.lastOrNull()?.takeIf { it.id == message.id }
            ?: latest.messages.firstOrNull { it.id == message.id }
        return visible == message
    }

    override fun onAssistantPresentation(target: ChatTarget?, message: MessageNode, answer: Boolean, drawn: Boolean) {
        viewModel.onLatencyPresentation(message.id, target, answer, drawn)
    }

    private fun showEditMessageDialog(target: ChatTarget?, message: MessageNode) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_chat_edit_message, null)
        val edit = dialogView.findViewById<EditText>(R.id.chat_edit_input)
        if (target is ChatTarget.Temporary) {
            edit.isSaveEnabled = false
            edit.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            edit.imeOptions = edit.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        edit.setText(message.content)
        edit.setSelection(edit.text.length)

        val dialog = PressAlertDialogBuilder(this)
            .setTitle(R.string.chat_edit_message_title)
            .setView(dialogView)
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.common_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val actionNanos = System.nanoTime()
                val text = edit.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) {
                    Toast.makeText(this, R.string.chat_message_empty, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (currentMessage(target, message.id) != null) {
                    // A user-confirmed edit requests navigation just like send,
                    // regenerate or branch selection. A later manual upward
                    // scroll can override this before the async reply appears.
                    if (!OrdinaryRunScreenRules.present(viewModel.state.value).composerBusy) {
                        scrollFollow.followExplicitly()
                    }
                    viewModel.editUserMessage(message.id, text, actionNanos)
                }
                dialog.dismiss()
            }
        }
        dialog.show()
        edit.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    // ---------------------------------------------------------------------------------
    // Conversation actions (ConversationAdapter.Callbacks)
    // ---------------------------------------------------------------------------------

    override fun onConversationClicked(conversation: Conversation) {
        closeDrawer()
        confirmTemporaryDeparture {
            if (viewModel.state.value.conversations.any { it.id == conversation.id }) {
                viewModel.openConversation(conversation.id)
            }
        }
    }

    override fun onConversationLongClicked(conversation: Conversation) {
        if (!screenMode(viewModel.state.value).allowHistoryManagement) {
            Toast.makeText(this, R.string.chat_temporary_history_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val options = arrayOf(
            getString(R.string.common_rename),
            getString(R.string.common_delete),
        )
        PressAlertDialogBuilder(this)
            .setTitle(conversation.title.ifBlank { getString(R.string.chat_new_chat) })
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRenameDialog(conversation)
                    1 -> confirmDelete(conversation)
                }
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    private fun showRenameDialog(conversation: Conversation) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_chat_edit_message, null)
        val edit = dialogView.findViewById<EditText>(R.id.chat_edit_input)
        edit.setSingleLine(true)
        edit.minLines = 1
        edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        edit.hint = getString(R.string.chat_rename_hint)
        edit.setText(conversation.title)
        edit.setSelection(edit.text.length)

        val dialog = PressAlertDialogBuilder(this)
            .setTitle(R.string.chat_rename_title)
            .setView(dialogView)
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.common_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val title = edit.text?.toString()?.trim().orEmpty()
                if (title.isEmpty()) {
                    Toast.makeText(this, R.string.chat_title_empty, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val now = viewModel.state.value
                if (screenMode(now).allowHistoryManagement && now.conversations.any { it.id == conversation.id }) {
                    viewModel.renameConversation(conversation.id, title)
                }
                dialog.dismiss()
            }
        }
        dialog.show()
        edit.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun confirmDelete(conversation: Conversation) {
        val title = conversation.title.ifBlank { getString(R.string.chat_new_chat) }
        PressAlertDialogBuilder(this)
            .setTitle(R.string.chat_delete_title)
            .setMessage(getString(R.string.chat_delete_message, title))
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.common_delete) { _, _ ->
                val now = viewModel.state.value
                if (screenMode(now).allowHistoryManagement && now.conversations.any { it.id == conversation.id }) {
                    viewModel.deleteConversation(conversation.id)
                }
            }
            .show()
    }

    // ---------------------------------------------------------------------------------
    // Small helpers
    // ---------------------------------------------------------------------------------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MAX_COMPOSER_LINES = 6
        const val DRAWER_ANIM_MS = 220L
        const val DRAWER_CLOSE_ANIM_MS = 180L
        const val TIME_TICK_MS = 1000L
        const val KEY_SCROLL_PRESENT = "chat_scroll_present"
        const val KEY_AUTO_FOLLOW = "chat_auto_follow"
        const val KEY_SCROLL_POSITION = "chat_scroll_position"
        const val KEY_SCROLL_OFFSET = "chat_scroll_offset"
        const val KEY_CONVERSATION_ID = "chat_scroll_conversation_id"
        const val KEY_PICKER_DRAFT_TOKEN = "chat_picker_draft_token"
        const val KEY_COMPOSER_TOKEN = "chat_composer_token"
        const val KEY_COMPOSER_SELECTION_START = "chat_composer_selection_start"
        const val KEY_COMPOSER_SELECTION_END = "chat_composer_selection_end"
        const val MAX_GENERATION_PARAM = 1_000_000
    }
}
