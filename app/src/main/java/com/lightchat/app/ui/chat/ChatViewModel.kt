package com.lightchat.app.ui.chat

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.data.backup.RestoreChatWork
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.ApiProfileRepository
import com.lightchat.app.data.AttachmentError
import com.lightchat.app.data.AttachmentException
import com.lightchat.app.data.AttachmentKind
import com.lightchat.app.data.AttachmentStore
import com.lightchat.app.data.AttachmentRepository
import com.lightchat.app.data.OrdinaryTurnCommitFailure
import com.lightchat.app.data.OrdinaryTurnCommitResult
import com.lightchat.app.data.OrdinaryTurnOperation
import com.lightchat.app.data.OrdinaryTurnPlan
import com.lightchat.app.data.OrdinaryTurnReceipt
import com.lightchat.app.data.OrdinaryTurnRepository
import com.lightchat.app.data.UnsettledOrdinaryRow
import com.lightchat.app.data.MemoryRepository
import com.lightchat.app.data.MemoryReadLease
import com.lightchat.app.data.MemoryRecipient
import com.lightchat.app.data.MemoryToolIntent
import com.lightchat.app.data.MemoryToolSession
import com.lightchat.app.data.MemoryProposalSource
import com.lightchat.app.data.MemoryProposalRequest
import com.lightchat.app.data.GenerationWriteResult
import com.lightchat.app.data.SearchSettingsRepository
import com.lightchat.app.data.document.DocumentKind
import com.lightchat.app.data.security.SecretCipherException
import com.lightchat.app.domain.ConversationTree
import com.lightchat.app.domain.ModelCapabilityGate
import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.domain.BudgetPlan
import com.lightchat.app.domain.ProviderBudgetLimits
import com.lightchat.app.domain.RequestBudgetPolicy
import com.lightchat.app.domain.AttachmentContextMetrics
import com.lightchat.app.domain.ChatContext
import com.lightchat.app.domain.DocumentContent
import com.lightchat.app.domain.MemoryRetrieval
import com.lightchat.app.domain.TitleGenerator
import com.lightchat.app.domain.defaultConversationTitle
import com.lightchat.app.model.LatencyAttemptKind
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryBudget
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.ModelSource
import com.lightchat.app.model.capabilities
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.SearchResult
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.ModelClientRouter
import com.lightchat.app.network.RequestTrace
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.search.TurnSearchPolicy
import com.lightchat.app.network.search.UserPage
import com.lightchat.app.network.search.BingRss
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireImage
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.network.search.SearchClient
import com.lightchat.app.network.search.SearchPrompt
import com.lightchat.app.network.search.SearchSources
import com.lightchat.app.network.search.SearchEvidence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.io.File
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * Owns chat screen state and independently scoped ordinary network generations.
 *
 * Threading model:
 * - [baseState] is the last persisted snapshot and is only mutated under [stateMutex]
 *   (always from the main dispatcher), or by [dismissMessage] on the main thread.
 * - While a message is streaming, its partial content lives in a [StreamingRun] and is
 *   merged into the displayed snapshot by [publish]. Per-run [StreamWorkCadence]
 *   coalesces visible presentation and durable partial writes independently.
 *   Final, cancelled and failed states are always written exactly by [finishRun].
 * - Ordinary generations use bounded independent slots; [stop] cancels only its exact
 *   owner. Temporary chat remains separate. Saved partial text is kept.
 */
class ChatViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {

    private val app: Application = application
    private val container = (application as LightChatApp).container
    private val profileRepo: ApiProfileRepository = container.apiProfiles
    private val conversationRepo: OrdinaryTurnRepository = container.conversations
    private val prefs = container.preferences
    private val client: ModelClientRouter = container.modelClients
    private val searchSettingsRepo: SearchSettingsRepository = container.searchSettings
    private val searchClient: SearchClient = container.searchClient
    private val attachmentRepo: AttachmentRepository = container.attachments
    private val attachmentStore: AttachmentStore = container.attachmentStore
    private val memoryRepo: MemoryRepository = container.memories

    private val stateMutex = Mutex()
    private var baseState = ChatUiState()
    private val temporarySession = TemporaryChatSession()
    private val sessionStorage = ChatSessionStorage(conversationRepo, temporarySession)
    private val temporaryWorkflow = TemporaryChatWorkflow(sessionStorage)
    private var temporaryTarget: ChatTarget.Temporary? = null
    private var temporaryGenerationOwner: ChatTarget.Temporary? = null
    private var temporarySearchPermit = DispatchPermit()
    private var screenForeground = false
    private data class OrdinaryScreen(val state: ChatUiState, val metrics: AttachmentContextMetrics)
    private var ordinaryScreen: OrdinaryScreen? = null

    // Text edits are synchronous on main, including while the persistence mutex is
    // suspended. Render them separately so typing never walks the conversation tree.
    private val draftSession = ComposerDraftSession(savedStateHandle.get<String>(DRAFT_TEXT_KEY).orEmpty())
    private val _composerDraft = MutableStateFlow(draftSession.current)
    val composerDraft: StateFlow<ComposerDraft> = _composerDraft.asStateFlow()

    private val _state = MutableStateFlow(ChatUiState(draftToken = draftSession.current.token))
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    // The separate TEMP owner keeps its original single-slot lifecycle.
    // All ordinary turns, including a first unsaved draft, reserve independent
    // capacity before actual durable preparation.
    private var generationJob: Job? = null
    private var temporaryLatencyTrace: RequestTrace? = null
    private var activeRun: StreamingRun? = null
    private val ordinaryRegistry = ConversationRunRegistry<Unit>().also { it.setDispatchEnabled(false) }
    private val ordinaryForeground = MutableStateFlow(false)
    private class OrdinaryBinding(
        val identity: RunIdentity,
        var admission: OrdinaryRunAdmission?,
        val latencyTrace: RequestTrace,
    ) {
        val gate = PreparedRunGate<StreamingRun>(identity)
        var searchPermit = DispatchPermit()
        var memoryToolIntent: MemoryToolIntent? = null
        // A navigation that arrived during preparation may continue only if
        // the requested send has actually committed (or was not a draft send).
        val prepared = CompletableDeferred<Boolean>()
        val ready = CompletableDeferred<Unit>()
        var job: Job? = null
        var run: StreamingRun? = null
        var committedPlaceholder: MessageNode? = null
        var collecting = false
        var explicitUserStop = false
    }
    private val ordinaryBindings = LinkedHashMap<RunIdentity, OrdinaryBinding>()

    private class FirstDraftBinding(
        val reservation: FirstDraftReservation,
        var admission: FirstDraftAdmission?,
        val latencyTrace: RequestTrace,
    ) {
        val searchPermit = DispatchPermit()
        var memoryToolIntent: MemoryToolIntent? = null
        val prepared = CompletableDeferred<Boolean>()
        var job: Job? = null
        var cancelled = false
        var explicitUserStop = false
        var committedPlaceholder: MessageNode? = null
        var ordinary: OrdinaryBinding? = null
        var generationSaveFailed = false
    }
    private var firstDraftBinding: FirstDraftBinding? = null

    // Retain only unresolved local transactions. They never own a network
    // slot or authorize another send until a real readback resolves them.
    private data class UnconfirmedTurn(
        val plan: OrdinaryTurnPlan,
        val attemptedDraft: ComposerDraft?,
        val origin: ChatTarget?,
        val searchMode: SearchMode,
        val thinkingLevel: ThinkingLevel,
        val generation: GenerationParams,
    )
    private val unconfirmedTurns = LinkedHashMap<String, UnconfirmedTurn>()
    /** Mode for the unsaved draft; persisted per conversation once one exists. */
    private var draftSearchMode: SearchMode = SearchMode.AUTO
    /** Thinking effort for the unsaved draft; persisted per conversation once one exists. */
    private var draftThinkingLevel: ThinkingLevel = ThinkingLevel.LOW
    /** Sampling/context limits for the unsaved draft; per conversation once one exists. */
    private var draftGeneration = GenerationParams.newConversationDefaults()
    private val generationSaveGate = GenerationSaveGate()
    private val messageRuns = HashMap<String, StreamingRun>()
    private val pendingDeletes = HashSet<String>()
    private var treeCache = ChatTreeCache()
    private var usageTracker = ChatUsageTracker()
    /** Stored attachment rows for the active conversation, used by the context estimate. */
    private var attachmentMetrics = AttachmentContextMetrics.Empty

    /** Last model explicitly picked per profile. Runtime only; never persisted. */
    private val preferredModelByProfile = HashMap<String, String>()

    // Epoch and leases are process-wide, not tied to whether this particular screen is visible.
    private val restoreWork = RestoreChatWork(container.restoreAdmission, viewModelScope) {
        showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_restore_work_active)))
    }

    // AndroidX may cancel this parent before calling onCleared. It owns all
    // normal restoreWork jobs including their noncancellable local finalizers.
    private val recoveryOwner = checkNotNull(viewModelScope.coroutineContext[Job])

    init {
        container.chatRecovery.registerOwner(recoveryOwner)
        restoreWork.launch { refreshInternal() }
    }

    // ---------------------------------------------------------------------------------
    // Public commands
    // ---------------------------------------------------------------------------------

    private fun visibleTarget(): ChatTarget? = temporaryTarget
        ?: baseState.conversation?.id?.let { ChatTarget.Persisted(it) }

    private fun visibleDraft(): ComposerDraft {
        val target = temporaryTarget ?: return draftSession.current
        // Never fall through to the ordinary draft even if a temporary owner
        // has just been revoked.
        return temporarySession.draft(target) ?: ComposerDraft("", 0L, "")
    }

    /** Synchronizes genuine text edits; never called for programmatic rendering. */
    fun updateComposerText(text: String, draftToken: String? = null) {
        if (draftToken != null && visibleDraft().token != draftToken) return
        val target = temporaryTarget
        if (target == null) draftSession.updateText(text) else temporarySession.updateDraft(target, text)
        publishDraft()
    }

    private fun publishDraft() {
        val current = visibleDraft()
        if (temporaryTarget == null) savedStateHandle[DRAFT_TEXT_KEY] = current.text
        _composerDraft.value = current
    }

    /**
     * Starts a brand-new process-memory-only owner. The ordinary composer,
     * pending attachments, selections and snapshot are retained separately.
     */
    fun enterTemporaryChat() {
        restoreWork.launch {
            stateMutex.withLock {
                if (!screenForeground || temporaryTarget != null || !baseState.loaded) return@withLock
                if (isBusy()) {
                    baseState = baseState.copy(notice = ChatNotice(NoticeKind.INFO, str(R.string.chat_run_temporary_wait)))
                    publish()
                    return@withLock
                }
                ordinaryScreen = OrdinaryScreen(baseState, attachmentMetrics)
                // Invalidate in-flight ordinary imports without touching existing
                // pending files or unsent text in that ordinary composer.
                container.memoryPrivacy.clearDraftTools(draftSession.current.token)
                draftSession.rotateScope()
                val target = temporarySession.open(UUID.randomUUID().toString(), System.currentTimeMillis())
                temporaryTarget = target
                val snapshot = checkNotNull(temporarySession.read(target))
                baseState = baseState.copy(
                    conversation = snapshot.conversation.copy(
                        profileId = baseState.selectedProfileId, modelId = baseState.selectedModelId,
                    ),
                    allMessages = emptyList(), messages = emptyList(), branchInfo = emptyMap(),
                    pendingAttachments = emptyList(), notice = null,
                    searchMode = SearchMode.AUTO, thinkingLevel = ThinkingLevel.LOW,
                    generationParams = GenerationParams.newConversationDefaults(), searching = false, streaming = false,
                    streamingMessageId = null, contextUsage = null, sessionUsage = null,
                )
                attachmentMetrics = AttachmentContextMetrics.Empty
                treeCache = ChatTreeCache()
                usageTracker = ChatUsageTracker()
                publishDraft()
                publish()
            }
        }
    }

    /** Only the exact visible temporary owner can be closed by its UI action. */
    fun closeTemporaryChat(target: ChatTarget.Temporary) {
        if (temporaryTarget != target) return
        // Refuse any fresh request immediately, even when the preparation
        // coroutine is suspended while owning stateMutex.
        revokeTemporaryImmediately(target)
        viewModelScope.launch {
            stateMutex.withLock {
                if (temporaryTarget == target) closeTemporaryLocked()
            }
        }
    }

    /** Called on the main dispatcher by the actual foreground activity lifecycle. */
    fun onForegroundChanged(foreground: Boolean, retainTemporary: Boolean = false) {
        screenForeground = foreground
        // Order the actual HTTP admission gate before signaling waiting jobs.
        // Already admitted ordinary requests ignore this reversible first-only
        // pause; temporary permits below remain independently revocable.
        ordinaryBindings.values.forEach { binding ->
            binding.gate.permit.setForegroundBeforeFirstDispatch(foreground)
        }
        ordinaryForeground.value = foreground
        dispatchOrdinaryTickets(ordinaryRegistry.setDispatchEnabled(foreground))
        if (!foreground) requestOrdinaryCheckpointOnStop()
        val target = temporaryTarget ?: run {
            publish()
            return
        }
        // The configuration gap closes ordinary first-dispatch admission
        // without ending the retained RAM-only temporary owner's generation.
        if (!foreground && retainTemporary) return
        temporarySession.setForeground(target, foreground)
        if (!foreground && temporaryGenerationOwner == target) {
            activeRun?.takeIf { it.identity.target == target }?.stopRequested = true
            generationJob?.cancel()
        }
        if (foreground && temporaryTarget == target && temporarySession.isCurrent(target)) publish()
        // Reopening the foreground never resumes a revoked request.
    }

    private fun revokeTemporaryImmediately(target: ChatTarget.Temporary) {
        if (temporaryTarget != target) return
        // Permit revocation is ordered with actual provider/search admission,
        // not merely waiting for a UI-state mutex or coroutine to finish.
        temporarySession.close(target)
        if (temporaryGenerationOwner == target) {
            activeRun?.takeIf { it.identity.target == target }?.let { run ->
                run.stopRequested = true
                run.ticker?.cancel()
                run.persister?.cancel()
                run.content.setLength(0)
                run.reasoning.setLength(0)
                run.searchResults = emptyList()
                messageRuns.remove(run.messageId)
            }
            generationJob?.cancel()
        }
    }

    private fun closeTemporaryLocked() {
        val target = temporaryTarget ?: return
        val suspended = checkNotNull(ordinaryScreen)
        revokeTemporaryImmediately(target)
        temporaryTarget = null
        ordinaryScreen = null
        baseState = suspended.state
        attachmentMetrics = suspended.metrics
        treeCache = ChatTreeCache()
        usageTracker = ChatUsageTracker()
        publishDraft()
        publish()
    }

    private fun syncTemporaryTree(target: ChatTarget.Temporary): Boolean {
        if (temporaryTarget != target) return false
        val snapshot = temporarySession.read(target) ?: return false
        baseState = baseState.copy(
            conversation = snapshot.conversation.copy(
                profileId = baseState.selectedProfileId, modelId = baseState.selectedModelId,
            ),
            allMessages = snapshot.messages,
        )
        return true
    }

    override fun onCleared() {
        ordinaryBindings.values.forEach { it.gate.permit.setForegroundBeforeFirstDispatch(false) }
        ordinaryForeground.value = false
        ordinaryRegistry.setDispatchEnabled(false)
        // No user Stop occurred just because Android destroyed the screen.
        // Independently remember unresolved durable attempts for exact local
        // recovery after this old scope (including finalizers) has exited.
        unconfirmedTurns.values.forEach { rememberUnsettledTerminal(it.plan.assistant, recoveryOwner) }
        firstDraftBinding?.let { cancelFirstDraftBinding(it, explicitUserStop = false) }
        ordinaryBindings.values.toList().forEach { cancelOrdinary(it, explicitUserStop = false) }
        closeTemporaryLocked()
        super.onCleared()
    }

    /** Reloads profiles, models, conversation list and the current conversation. */
    fun refresh() {
        val preparation = visiblePreparation()
        restoreWork.launch {
            if (preparation?.await() == false) return@launch
            val unresolved = visibleUnconfirmedTurn()
            if (unresolved != null) {
                resolveUnconfirmedTurn(unresolved)
                if (unconfirmedTurns[unresolved.plan.conversation.id] === unresolved) return@launch
            }
            refreshInternal()
        }
    }

    /** Clears the transient banner. */
    fun dismissMessage() {
        viewModelScope.launch {
            stateMutex.withLock {
                if (baseState.notice == null) return@withLock
                val dismissed = baseState.notice
                visibleRun()?.let { run ->
                        if (run.searchWarning == dismissed) run.searchWarningDismissed = true
                    }
                baseState = baseState.copy(notice = null)
                publish()
            }
        }
    }

    /** Resets to a fresh unsaved conversation. Nothing is written until the first send. */
    fun newConversation() {
        val preparation = visiblePreparation()
        temporaryTarget?.let(::revokeTemporaryImmediately)
        restoreWork.launch {
            if (preparation?.await() == false) return@launch
            stateMutex.withLock {
                closeTemporaryLocked()
                prefs.lastConversationId = null
                draftSearchMode = SearchMode.AUTO
                draftThinkingLevel = ThinkingLevel.LOW
                draftGeneration = GenerationParams.newConversationDefaults()
                clearPendingLocked()
                attachmentMetrics = AttachmentContextMetrics.Empty
                val base = baseState
                val selection = globalSelection(base.profiles, base.modelsByProfile)
                baseState = base.copy(
                    conversation = null,
                    allMessages = emptyList(),
                    messages = emptyList(),
                    branchInfo = emptyMap(),
                    selectedProfileId = selection.first,
                    selectedModelId = selection.second,
                    selectedModelLabel = labelFor(selection.first, selection.second, base.modelsByProfile),
                    searchMode = draftSearchMode,
                    thinkingLevel = draftThinkingLevel,
                    generationParams = draftGeneration,
                    notice = null,
                )
                publish()
            }
        }
    }

    /**
     * Sets how the current conversation (or the unsaved draft) uses web search.
     * The choice is stored per conversation; a new draft always starts at AUTO.
     */
    fun setSearchMode(mode: SearchMode) {
        val origin = visibleTarget()
        val token = visibleDraft().token
        val birth = visibleFirstDraftBinding()
        // Local memory tools have their own per-chat consent. Only the
        // one-shot sensitive grant depends on an offline search setting.
        if (mode != SearchMode.OFF && origin is ChatTarget.Persisted) {
            container.memoryPrivacy.revokeSensitive(origin.id)
        }
        // Turning search off is a synchronous revocation of this exact
        // owner's external search permission, including durable preparation.
        // Turning it back on applies only to subsequent admitted turns.
        if (mode == SearchMode.OFF) {
            ordinaryBinding(origin)?.searchPermit?.revoke()
            birth?.searchPermit?.revoke()
            runFor(origin)?.searchPermit?.revoke()
            if (origin is ChatTarget.Temporary && temporaryGenerationOwner == origin) {
                temporarySearchPermit.revoke()
            }
        }
        restoreWork.launch {
            stateMutex.withLock {
                val current = visibleTarget()
                val sameBirth = origin == null && current is ChatTarget.Persisted &&
                    birth?.ordinary?.identity?.target == current
                if (current != origin && !sameBirth) return@withLock
                if (current == null && !draftSession.isCurrent(token)) return@withLock
                if (origin is ChatTarget.Temporary && !temporarySession.isCurrent(origin)) return@withLock
                val base = baseState
                val conversationId = base.conversation?.id
                if (temporaryTarget == null) {
                    if (conversationId == null) draftSearchMode = mode
                    else prefs.setSearchModeForConversation(conversationId, mode)
                }
                var notice = base.notice
                if (mode == SearchMode.OFF) {
                    if (notice?.action == NoticeAction.OPEN_SEARCH_SETTINGS) notice = null
                } else {
                    val settings = io { searchSettingsRepo.load() }.getOrNull()
                    if (settings == null || !settings.isConfigured) {
                        notice = ChatNotice(
                            NoticeKind.ERROR,
                            str(R.string.chat_search_not_configured),
                            NoticeAction.OPEN_SEARCH_SETTINGS,
                        )
                    }
                }
                baseState = base.copy(searchMode = mode, notice = notice)
                publish()
            }
        }
    }

    /**
     * Sets the reasoning effort for the active conversation or unsaved draft.
     * AUTO means no explicit effort is sent to the provider.
     */
    fun setThinkingLevel(level: ThinkingLevel) {
        val origin = temporaryTarget
        restoreWork.launch {
            stateMutex.withLock {
                if (temporaryTarget != origin || (origin != null && !temporarySession.isCurrent(origin))) return@withLock
                val base = baseState
                val conversationId = base.conversation?.id
                if (temporaryTarget == null) {
                    if (conversationId == null) draftThinkingLevel = level
                    else prefs.setThinkingLevelForConversation(conversationId, level)
                }
                baseState = base.copy(thinkingLevel = level)
                publish()
            }
        }
    }

    /** Match the actual visible owner, not merely the earlier rendered options sheet. */
    private fun generationSaveState(): ChatUiState = _state.value.copy(
        loaded = baseState.loaded,
        activeTarget = visibleTarget(),
        draftToken = visibleDraft().token,
        selectedProfileId = baseState.selectedProfileId,
        selectedModelId = baseState.selectedModelId,
        modelsByProfile = baseState.modelsByProfile,
        streaming = visibleBusy(),
    )

    /**
     * Reserve the exact save synchronously, before any suspending work.
     * Only an acknowledged ordinary preference commit (or the same RAM
     * draft/temporary owner) publishes new values. In-flight turns retain
     * their already captured settings.
     */
    internal fun saveGenerationParams(
        scope: ChatOptionsScope,
        expectedModel: ChatOptionsModelKey?,
        params: GenerationParams,
        onResult: (Boolean) -> Unit,
    ): Boolean {
        val ticket = generationSaveGate.begin(scope, expectedModel, params, generationSaveState()) ?: run {
            showNoticeAsync(ChatNotice(NoticeKind.ERROR, str(
                if (generationSaveGate.pending) R.string.chat_generation_save_pending
                else R.string.chat_run_request_stale,
            )))
            return false
        }
        publish()
        val job = restoreWork.start {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                var saved = false
                try {
                    stateMutex.withLock {
                        if (!generationSaveGate.canCommit(ticket, generationSaveState())) return@withLock
                        val target = ticket.scope.target
                        val result = when (target) {
                            is ChatTarget.Persisted -> {
                                // No other scope can cross the state lock or
                                // consume the proposed values during this commit.
                                withContext(NonCancellable + Dispatchers.IO) {
                                    prefs.commitGenerationForConversation(target.id, ticket.params)
                                }
                            }
                            is ChatTarget.Temporary -> if (temporarySession.isCurrent(target)) {
                                GenerationWriteResult.SAVED
                            } else return@withLock
                            null -> {
                                draftGeneration = ticket.params
                                GenerationWriteResult.SAVED
                            }
                        }
                        if (!generationSaveGate.canCommit(ticket, generationSaveState())) return@withLock
                        if (result == GenerationWriteResult.SAVED) {
                            baseState = baseState.copy(generationParams = ticket.params, notice = null)
                            saved = true
                        } else {
                            val resource = if (result == GenerationWriteResult.UNCONFIRMED)
                                R.string.chat_generation_save_unconfirmed else R.string.chat_generation_save_failed
                            baseState = baseState.copy(notice = ChatNotice(NoticeKind.ERROR, str(resource)))
                        }
                    }
                } finally {
                    if (generationSaveGate.finish(ticket)) publish()
                    onResult(saved)
                }
            }
        }
        if (job == null) {
            if (generationSaveGate.finish(ticket)) publish()
            return false
        }
        return true
    }

    private fun generationAllowsSubmission(): Boolean {
        if (!baseState.loaded || !container.chatRecovery.maySubmit(recoveryOwner)) {
            showNoticeAsync(ChatNotice(NoticeKind.ERROR, str(R.string.chat_recovery_unconfirmed)))
            // Retry only the local recovery/readback; a second deliberate send
            // after a confirmed refresh is required, never an automatic HTTP.
            refresh()
            return false
        }
        if (generationSaveGate.pending) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_generation_save_pending)))
            return false
        }
        val target = visibleTarget() as? ChatTarget.Persisted
        if (target != null && prefs.hasUnconfirmedGeneration(target.id)) {
            showNoticeAsync(ChatNotice(NoticeKind.ERROR, str(R.string.chat_generation_save_unconfirmed)))
            return false
        }
        return true
    }

    /** Only actual ordinary history entries are eligible for a durable operation. */
    private fun knownPersistedId(id: String): Boolean =
        baseState.conversations.any { it.id == id } ||
            (temporaryTarget == null && baseState.conversation?.id == id)

    /** Loads a persisted conversation as the visible one. */
    fun openConversation(id: String) {
        if (id.isBlank() || !knownPersistedId(id) || temporaryTarget?.id == id) return
        val preparation = visiblePreparation()
        temporaryTarget?.let(::revokeTemporaryImmediately)
        restoreWork.launch {
            if (preparation?.await() == false) return@launch
            stateMutex.withLock {
                if (!knownPersistedId(id) || temporaryTarget?.id == id) return@withLock
                closeTemporaryLocked()
                clearPendingLocked()
                loadConversationLocked(id)
            }
        }
    }

    /**
     * Imports a picked image or text document into app-private storage and
     * adds it to the composer's pending list. Nothing is linked into the
     * database until send.
     */
    fun addAttachment(uri: Uri, draftToken: String) {
        if (temporaryTarget != null) return // Text-only; never start a file import for a temporary owner.
        restoreWork.launch {
            if (temporaryTarget != null) return@launch
            if (!draftSession.isCurrent(draftToken)) return@launch
            if (!ChatComposerRules.canAddAttachment(baseState.pendingAttachments.size)) {
                showDraftNotice(draftToken, ChatNotice(NoticeKind.ERROR, str(R.string.chat_attachment_limit)))
                return@launch
            }
            val inspected = io { attachmentStore.inspect(uri) }
            if (temporaryTarget != null || !draftSession.isCurrent(draftToken)) return@launch
            val candidate = inspected.getOrNull()
            if (candidate == null) {
                showDraftNotice(draftToken, ChatNotice(NoticeKind.ERROR, attachmentErrorMessage(inspected.exceptionOrNull())))
                return@launch
            }
            if (candidate.kind == AttachmentKind.IMAGE &&
                ModelCapabilityGate.blocksImageInput(selectedModel(baseState), hasImages = true)
            ) {
                showDraftNotice(draftToken, ChatNotice(NoticeKind.ERROR, str(R.string.chat_model_no_image_support)))
                return@launch
            }

            consumeAttachmentImport(
                isCurrent = { temporaryTarget == null && draftSession.isCurrent(draftToken) },
                importer = { io { attachmentStore.import(uri) } },
                onFailure = { error ->
                    showDraftNotice(draftToken, ChatNotice(NoticeKind.ERROR, attachmentErrorMessage(error)))
                },
                deleteUnclaimed = { imported ->
                    io { withContext(Dispatchers.IO) { attachmentStore.delete(imported.localPath) } }
                },
            ) { imported, claim ->
                val documentKind = DocumentKind.fromMimeType(imported.mimeType)
                var estimatedTokens = 0
                if (documentKind != null) {
                    val text = io { attachmentStore.readDocumentText(imported.localPath) }.getOrNull()
                    val estimate = text?.let { ContextBudget.estimateTokens(it) } ?: 0
                    estimatedTokens = minOf(estimate, ContextBudget.MAX_SINGLE_DOCUMENT_TOKENS)
                }
                stateMutex.withLock {
                    // A different chat, another unsaved draft, or a successful send can
                    // invalidate this import while its I/O or mutex acquisition waits.
                    if (temporaryTarget != null || !draftSession.isCurrent(draftToken)) return@withLock
                    val base = baseState
                    if (documentKind == null &&
                        ModelCapabilityGate.blocksImageInput(selectedModel(base), hasImages = true)
                    ) {
                        baseState = base.copy(
                            notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_model_no_image_support)),
                        )
                        publish()
                        return@withLock
                    }
                    if (!ChatComposerRules.canAddAttachment(base.pendingAttachments.size)) {
                        baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_attachment_limit)))
                        publish()
                        return@withLock
                    }
                    val next = base.copy(
                        pendingAttachments = base.pendingAttachments + PendingAttachment(
                            id = imported.id,
                            displayName = imported.displayName,
                            mimeType = imported.mimeType,
                            sizeBytes = imported.sizeBytes,
                            localPath = imported.localPath,
                            documentKind = documentKind,
                            estimatedTokens = estimatedTokens,
                        ),
                        notice = null,
                    )
                    if (!claim()) return@withLock
                    baseState = next
                    publish()
                }
            }
        }
    }

    private suspend fun showDraftNotice(draftToken: String, notice: ChatNotice) {
        stateMutex.withLock {
            if (visibleDraft().token != draftToken) return@withLock
            baseState = baseState.copy(notice = notice)
            publish()
        }
    }

    /** Removes one pending image and deletes its imported file. */
    fun removePendingAttachment(id: String) {
        if (id.isBlank()) return
        restoreWork.launch {
            stateMutex.withLock {
                if (temporaryTarget != null) return@withLock
                val base = baseState
                val pending = base.pendingAttachments.firstOrNull { it.id == id } ?: return@withLock
                baseState = base.copy(pendingAttachments = base.pendingAttachments.filterNot { it.id == id })
                withContext(NonCancellable + Dispatchers.IO) {
                    deletePendingFileIfUnreferenced(pending)
                }
                publish()
            }
        }
    }

    fun renameConversation(id: String, title: String) {
        val trimmed = title.trim()
        if (id.isBlank() || trimmed.isEmpty() || temporaryTarget != null || !knownPersistedId(id)) return
        restoreWork.launch {
            stateMutex.withLock {
                if (temporaryTarget != null || !knownPersistedId(id)) return@withLock
                val base = baseState
                if (io { conversationRepo.renameConversation(id, trimmed) }.isFailure) {
                    baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_rename_failed)))
                    publish()
                    return@withLock
                }
                baseState = base.copy(
                    conversations = base.conversations.map { if (it.id == id) it.copy(title = trimmed) else it },
                    conversation = base.conversation?.let { if (it.id == id) it.copy(title = trimmed) else it },
                )
                publish()
            }
        }
    }

    fun deleteConversation(id: String) {
        if (id.isBlank() || temporaryTarget != null || !knownPersistedId(id)) return
        restoreWork.launch {
            if (temporaryTarget != null || !knownPersistedId(id)) return@launch
            val target = ChatTarget.Persisted(id)
            val ordinary = ordinaryBinding(target)
            if (ordinary != null) {
                // No new admission for this owner until cancellation and its
                // own durable terminal cleanup are finished.
                pendingDeletes.add(id)
                try {
                    cancelOrdinary(ordinary)
                    ordinary.job?.join()
                    stateMutex.withLock { deleteLocked(id) }
                } finally {
                    pendingDeletes.remove(id)
                }
                return@launch
            }
            val run = activeRun
            if (run != null && run.identity.target == target) {
                // Never delete rows a running stream may still write to: stop, wait, then delete.
                run.stopRequested = true
                run.job?.cancel()
                run.job?.join()
            }
            stateMutex.withLock { deleteLocked(id) }
        }
    }

    fun selectModel(profileId: String, modelId: String) {
        val origin = temporaryTarget
        restoreWork.launch {
            stateMutex.withLock {
                if (temporaryTarget != origin || (origin != null && !temporarySession.isCurrent(origin))) return@withLock
                val base = baseState
                if (base.profiles.none { it.id == profileId }) return@withLock
                if (base.modelsByProfile[profileId].orEmpty().none { it.modelId == modelId }) return@withLock
                if (temporaryTarget != null) {
                    baseState = base.copy(
                        conversation = base.conversation?.copy(profileId = profileId, modelId = modelId),
                        selectedProfileId = profileId, selectedModelId = modelId,
                        selectedModelLabel = labelFor(profileId, modelId, base.modelsByProfile), notice = null,
                    )
                    publish()
                    return@withLock
                }
                preferredModelByProfile[profileId] = modelId
                prefs.defaultProfileId = profileId
                var conversation = base.conversation
                var notice: ChatNotice? = null
                val current = conversation
                if (current != null && (current.profileId != profileId || current.modelId != modelId)) {
                    if (io { conversationRepo.updateConversationModel(current.id, profileId, modelId) }.isSuccess) {
                        conversation = current.copy(profileId = profileId, modelId = modelId)
                    } else {
                        notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save))
                    }
                }
                baseState = base.copy(
                    conversation = conversation,
                    selectedProfileId = profileId,
                    selectedModelId = modelId,
                    selectedModelLabel = labelFor(profileId, modelId, base.modelsByProfile),
                    notice = notice,
                )
                publish()
            }
        }
    }

    /**
     * Overrides the selected model's image-input capability and persists it.
     * Only `vision` is written back: other capability fields and the model's
     * source/owning columns stay untouched. If the row vanished from storage,
     * `saveModel` re-inserts this model; if nothing is selected, this is a no-op.
     */
    fun setSelectedModelVision(supported: Boolean) {
        if (temporaryTarget != null) return
        restoreWork.launch {
            stateMutex.withLock {
                if (temporaryTarget != null) return@withLock
                val base = baseState
                val profileId = base.selectedProfileId ?: return@withLock
                val modelId = base.selectedModelId ?: return@withLock
                val existing = base.modelsByProfile[profileId].orEmpty()
                    .firstOrNull { it.modelId == modelId } ?: return@withLock
                val updated = ModelCapabilityGate.withVision(existing, supported)
                if (io { profileRepo.saveModel(updated) }.isFailure) {
                    baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save)))
                    publish()
                    return@withLock
                }
                val modelsByProfile = base.modelsByProfile.toMutableMap()
                modelsByProfile[profileId] = base.modelsByProfile[profileId].orEmpty().map {
                    if (it.modelId == modelId) updated else it
                }
                val notice = base.notice?.takeUnless {
                    supported && it.message == str(R.string.chat_model_no_image_support)
                }
                baseState = base.copy(
                    modelsByProfile = modelsByProfile,
                    notice = notice,
                )
                publish()
            }
        }
    }

    fun send(draftToken: String, pendingIds: List<String>, actionNanos: Long = System.nanoTime()): Boolean {
        if (!generationAllowsSubmission()) return false
        val temp = temporaryTarget
        if (temp == null && requestUnconfirmedReadback()) return false
        val attempted = visibleDraft()
        if (temp != null && (!screenForeground || pendingIds.isNotEmpty())) return false
        if (attempted.token != draftToken) return false
        val clean = attempted.text.trim()
        if (baseState.pendingAttachments.map { it.id } != pendingIds) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_attachment_draft_changed)))
            return false
        }
        if (!ChatComposerRules.canSend(clean, baseState.pendingAttachments.size)) {
            showNoticeAsync(ChatNotice(NoticeKind.ERROR, str(R.string.chat_message_empty)))
            return false
        }
        if (temp != null && isBusy()) return false
        val base = baseState
        val profileId = base.selectedProfileId
        val modelId = base.selectedModelId
        if (profileId == null || modelId == null) {
            showNoticeAsync(
                ChatNotice(NoticeKind.ERROR, str(R.string.chat_configure_model), NoticeAction.OPEN_SETTINGS),
            )
            return false
        }
        if (base.profiles.none { it.id == profileId } ||
            base.modelsByProfile[profileId].orEmpty().none { it.modelId == modelId }
        ) {
            showNoticeAsync(
                ChatNotice(NoticeKind.ERROR, str(R.string.chat_model_unavailable), NoticeAction.OPEN_SETTINGS),
            )
            return false
        }
        return if (temp != null) {
            startGeneration(temp, actionNanos) { prepareTemporary(temp, TemporaryCommand.Send(attempted, pendingIds)) }
        } else if (visibleTarget() is ChatTarget.Persisted) {
            startExistingOrdinary(OrdinaryCommand.Send(attempted, pendingIds), actionNanos)
        } else {
            startFirstDraft(OrdinaryCommand.Send(attempted, pendingIds), actionNanos)
        }
    }

    /** Cancels only the exact visible, not-yet-bound first-draft reservation. */
    fun cancelFirstDraft(attemptId: String) {
        val binding = visibleFirstDraftBinding()?.takeIf { it.reservation.attempt.attemptId == attemptId } ?: return
        cancelFirstDraftBinding(binding)
    }

    /** Stops only the matching generation. Ordinary partials persist; temporary partials stay in RAM. */
    fun stop(identity: RunIdentity) {
        ordinaryBindings[identity]?.let {
            cancelOrdinary(it)
            return
        }
        val run = activeRun?.takeIf { it.identity == identity } ?: return
        if (identity.target is ChatTarget.Temporary) temporarySession.stop(identity)
        run.stopRequested = true
        run.job?.cancel()
    }

    /** The UI's scoped stop also covers a preparation before a run is registered. */
    fun stop(target: ChatTarget?, identity: RunIdentity?) {
        if (identity != null) {
            // A scoped ordinary binding never responds to a stop from another row.
            if (identity.target == target ||
                (ordinaryBindings[identity] == null && identity.target is ChatTarget.Persisted)) stop(identity)
            return
        }
        ordinaryBinding(target)?.let {
            if (target == visibleTarget()) cancelOrdinary(it)
            return
        }
        if (activeRun != null || visibleTarget() != target) return
        if (temporaryGenerationOwner != null && temporaryGenerationOwner != target) return
        generationJob?.cancel()
    }

    /** Compatibility for the existing ordinary composer. New UI actions can pass their owner. */
    fun stop() {
        visibleFirstDraftBinding()?.let { cancelFirstDraft(it.reservation.attempt.attemptId); return }
        val target = visibleTarget()
        val identified = ordinaryBinding(target)?.identity ?: activeRun?.identity
        stop(target, identified)
    }

    /** Runtime setting: defaults to three; shrinking never cancels already dispatched work. */
    fun setConversationRunLimit(limit: Int) {
        if (limit !in ConversationRunRegistry.MIN_LIMIT..ConversationRunRegistry.MAX_LIMIT) return
        dispatchOrdinaryTickets(ordinaryRegistry.setLimit(limit))
        publish()
    }

    /** Generates a new sibling reply under the same parent as the given assistant message. */
    fun regenerate(messageId: String, actionNanos: Long = System.nanoTime()) {
        if (!generationAllowsSubmission()) return
        val temp = temporaryTarget
        if (temp == null && requestUnconfirmedReadback()) return
        if (temp != null) {
            if (!isBusy() && screenForeground) startGeneration(temp, actionNanos) {
                prepareTemporary(temp, TemporaryCommand.Regenerate(messageId))
            }
        } else if (visibleTarget() is ChatTarget.Persisted) {
            startExistingOrdinary(OrdinaryCommand.Regenerate(messageId), actionNanos)
        }
    }

    /** Creates a sibling user message under the original parent and answers it. */
    fun editUserMessage(messageId: String, newText: String, actionNanos: Long = System.nanoTime()) {
        if (!generationAllowsSubmission()) return
        val temp = temporaryTarget
        if (temp == null && requestUnconfirmedReadback()) return
        if (temp != null) {
            if (!isBusy() && screenForeground) startGeneration(temp, actionNanos) {
                prepareTemporary(temp, TemporaryCommand.Edit(messageId, newText))
            }
        } else if (visibleTarget() is ChatTarget.Persisted) {
            startExistingOrdinary(OrdinaryCommand.Edit(messageId, newText), actionNanos)
        }
    }

    /** Switches the visible branch to the subtree of [siblingId]. */
    fun switchBranch(messageId: String, siblingId: String) {
        if (messageId.isBlank() || siblingId.isBlank() || messageId == siblingId) return
        val origin = temporaryTarget
        restoreWork.launch {
            stateMutex.withLock {
                if (temporaryTarget != origin || (origin != null && !temporarySession.isCurrent(origin))) return@withLock
                val base = baseState
                val conversation = base.conversation ?: return@withLock
                if (visibleRun() != null || ordinaryBinding(visibleTarget()) != null) return@withLock
                val current = base.allMessages.firstOrNull { it.id == messageId } ?: return@withLock
                val target = base.allMessages.firstOrNull { it.id == siblingId } ?: return@withLock
                if (target.parentId != current.parentId || target.role != current.role) return@withLock
                val temp = temporaryTarget
                if (temp != null) {
                    if (sessionStorage.selectBranch(temp, siblingId)) {
                        syncTemporaryTree(temp)
                        baseState = baseState.copy(notice = null)
                    } else {
                        baseState = baseState.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save)))
                    }
                    publish()
                    return@withLock
                }
                val leaf = try {
                    ConversationTree.deepestDescendant(base.allMessages, target.id).id
                } catch (e: IllegalArgumentException) {
                    return@withLock
                }
                if (io { conversationRepo.setActiveLeaf(conversation.id, leaf) }.isFailure) {
                    baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save)))
                    publish()
                    return@withLock
                }
                baseState = base.copy(
                    conversation = conversation.copy(activeLeafId = leaf),
                    notice = null,
                )
                publish()
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Loading
    // ---------------------------------------------------------------------------------

    private suspend fun refreshInternal() {
        // Both init and onResume pass the same process startup/cleanup gate;
        // a second Activity cannot rerun whole-database stale marking or load
        // a half-finished cancelled owner. This is inside an actual restore lease.
        if (!container.chatRecovery.prepare(recoveryOwner)) {
            stateMutex.withLock {
                baseState = baseState.copy(loaded = false,
                    notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_recovery_unconfirmed)))
                publish()
            }
            return
        }
        stateMutex.withLock {
            val current = baseState
            val temp = temporaryTarget
            val profiles = io { profileRepo.listProfiles() }.getOrNull()
            if (profiles == null) {
                baseState = current.copy(
                    loaded = true,
                    notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_load)),
                )
                publish()
                return@withLock
            }
            var loadFailed = false
            val modelsByProfile = LinkedHashMap<String, List<ModelInfo>>()
            for (profile in profiles) {
                val loaded = io { profileRepo.listModels(profile.id) }
                if (loaded.isFailure) {
                    loadFailed = true
                    modelsByProfile[profile.id] = current.modelsByProfile[profile.id].orEmpty()
                    continue
                }
                var models = loaded.getOrDefault(emptyList())
                val defaultModelId = profile.defaultModelId?.trim().orEmpty()
                if (models.isEmpty() && defaultModelId.isNotEmpty()) {
                    // Contract: when a profile lists no models but names a default, offer that
                    // default and persist it as a MANUAL model so it is selectable.
                    val manual = ModelInfo(
                        profileId = profile.id,
                        modelId = defaultModelId,
                        displayName = null,
                        source = ModelSource.MANUAL,
                    )
                    if (temp != null || io { profileRepo.saveModel(manual) }.isSuccess) {
                        models = listOf(manual)
                    } else {
                        loadFailed = true
                    }
                }
                modelsByProfile[profile.id] = models
            }

            if (temp != null) {
                // Only global model/profile configuration is refreshed. Do not look
                // up the synthetic temporary conversation in SQLite or restore a
                // normal last-conversation id on top of its tree.
                val selection = effectiveSelection(current.conversation, profiles, modelsByProfile)
                baseState = current.copy(
                    loaded = true, profiles = profiles, modelsByProfile = modelsByProfile,
                    selectedProfileId = selection.first, selectedModelId = selection.second,
                    selectedModelLabel = labelFor(selection.first, selection.second, modelsByProfile),
                    notice = if (loadFailed) ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_load)) else current.notice,
                )
                publish()
                return@withLock
            }
            val conversationsResult = io { conversationRepo.listConversations() }
            if (conversationsResult.isFailure) loadFailed = true

            var conversation = current.conversation
            var allMessages = current.allMessages
            if (conversation == null) {
                val savedId = prefs.lastConversationId
                if (!savedId.isNullOrBlank()) {
                    val restoredResult = io { conversationRepo.getConversation(savedId) }
                    if (restoredResult.isFailure) {
                        loadFailed = true
                    } else {
                        val restored = restoredResult.getOrNull()
                        if (restored == null) {
                            // Stale or corrupt last-conversation id: fall back to the draft.
                            prefs.lastConversationId = null
                        } else {
                            conversation = restored
                        }
                    }
                }
            }
            val openConversation = conversation
            if (openConversation != null) {
                val freshResult = io { conversationRepo.getConversation(openConversation.id) }
                if (freshResult.isFailure) {
                    loadFailed = true
                } else {
                    val fresh = freshResult.getOrNull()
                    if (fresh == null) {
                        // The open conversation was deleted elsewhere.
                        conversation = null
                        allMessages = emptyList()
                        if (prefs.lastConversationId == openConversation.id) prefs.lastConversationId = null
                    } else {
                        val messages = io { conversationRepo.messages(fresh.id) }.getOrNull()
                        if (messages == null) {
                            loadFailed = true
                            conversation = fresh
                        } else {
                            val leaf = normalizedLeaf(fresh, messages)
                            if (leaf != fresh.activeLeafId) io { conversationRepo.setActiveLeaf(fresh.id, leaf) }
                            conversation = fresh.copy(activeLeafId = leaf)
                            allMessages = messages
                            prefs.lastConversationId = fresh.id
                        }
                    }
                }
            }
            val changedScope = conversation?.id != current.conversation?.id
            if (changedScope) clearPendingLocked()
            refreshAttachmentMetrics(conversation?.id)

            val selection = effectiveSelection(conversation, profiles, modelsByProfile)
            val activeSearchMode = if (conversation == null) {
                draftSearchMode
            } else {
                prefs.searchModeForConversation(conversation.id)
            }
            val activeThinkingLevel = if (conversation == null) {
                draftThinkingLevel
            } else {
                prefs.thinkingLevelForConversation(conversation.id)
            }
            val activeGeneration = if (conversation == null) {
                draftGeneration
            } else {
                prefs.generationForConversation(conversation.id)
            }
            baseState = current.copy(
                loaded = true,
                conversation = conversation,
                allMessages = allMessages,
                pendingAttachments = if (changedScope) emptyList() else current.pendingAttachments,
                conversations = conversationsResult.getOrElse { current.conversations },
                profiles = profiles,
                modelsByProfile = modelsByProfile,
                selectedProfileId = selection.first,
                selectedModelId = selection.second,
                selectedModelLabel = labelFor(selection.first, selection.second, modelsByProfile),
                searchMode = activeSearchMode,
                thinkingLevel = activeThinkingLevel,
                generationParams = activeGeneration,
                searching = false,
                notice = if (loadFailed) ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_load)) else null,
            )
            publish()
        }
    }

    private suspend fun loadConversationLocked(id: String) {
        if (temporaryTarget != null) return
        val base = baseState
        val conversation = io { conversationRepo.getConversation(id) }.getOrNull()
        if (conversation == null) {
            if (prefs.lastConversationId == id) prefs.lastConversationId = null
            baseState = base.copy(
                notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_conversation_missing)),
            )
            publish()
            return
        }
        val messages = io { conversationRepo.messages(id) }.getOrNull()
        if (messages == null) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_load)))
            publish()
            return
        }
        val leaf = normalizedLeaf(conversation, messages)
        if (leaf != conversation.activeLeafId) io { conversationRepo.setActiveLeaf(id, leaf) }
        val normalized = conversation.copy(activeLeafId = leaf)
        refreshAttachmentMetrics(normalized.id)
        val selection = effectiveSelection(normalized, base.profiles, base.modelsByProfile)
        prefs.lastConversationId = normalized.id
        baseState = base.copy(
            conversation = normalized,
            allMessages = messages,
            selectedProfileId = selection.first,
            selectedModelId = selection.second,
            selectedModelLabel = labelFor(selection.first, selection.second, base.modelsByProfile),
            searchMode = prefs.searchModeForConversation(normalized.id),
            thinkingLevel = prefs.thinkingLevelForConversation(normalized.id),
            generationParams = prefs.generationForConversation(normalized.id),
            searching = false,
            notice = runFor(ChatTarget.Persisted(normalized.id))
                ?.takeUnless { it.searchWarningDismissed }?.searchWarning,
        )
        publish()
    }

    private suspend fun deleteLocked(id: String) {
        if (temporaryTarget != null) return
        val ordinary = ordinaryBinding(ChatTarget.Persisted(id))
        if (ordinary != null) {
            // Only the explicit cancelling delete path above waits and retries.
            cancelOrdinary(ordinary)
            return
        }
        val active = activeRun
        if (active?.identity?.target == ChatTarget.Persisted(id)) {
            // The stream is still registered: stop it and delete after it has wound down.
            pendingDeletes.add(id)
            active.stopRequested = true
            active.job?.cancel()
            return
        }
        if (io { conversationRepo.deleteConversation(id) }.isFailure) {
            baseState = baseState.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_delete_failed)))
            publish()
            return
        }
        pendingDeletes.remove(id)
        if (prefs.lastConversationId == id) prefs.lastConversationId = null
        prefs.clearSearchModeForConversation(id)
        prefs.clearThinkingLevelForConversation(id)
        prefs.clearGenerationForConversation(id)
        val wasCurrent = baseState.conversation?.id == id
        if (wasCurrent) {
            clearPendingLocked()
            attachmentMetrics = AttachmentContextMetrics.Empty
        }
        val base = baseState
        val conversations = io { conversationRepo.listConversations() }
            .getOrElse { base.conversations.filterNot { it.id == id } }
        if (wasCurrent) {
            draftSearchMode = SearchMode.AUTO
            draftThinkingLevel = ThinkingLevel.LOW
            draftGeneration = GenerationParams.newConversationDefaults()
            val selection = globalSelection(base.profiles, base.modelsByProfile)
            baseState = base.copy(
                conversations = conversations,
                conversation = null,
                allMessages = emptyList(),
                messages = emptyList(),
                branchInfo = emptyMap(),
                selectedProfileId = selection.first,
                selectedModelId = selection.second,
                selectedModelLabel = labelFor(selection.first, selection.second, base.modelsByProfile),
                searchMode = draftSearchMode,
                thinkingLevel = draftThinkingLevel,
                generationParams = draftGeneration,
                searching = false,
                notice = null,
            )
        } else {
            baseState = base.copy(conversations = conversations)
        }
        publish()
    }

    // ---------------------------------------------------------------------------------
    // Selection rules
    // ---------------------------------------------------------------------------------

    private fun pickModel(
        profile: ApiProfile,
        candidates: List<String?>,
        models: Map<String, List<ModelInfo>>,
    ): ModelInfo? {
        val list = models[profile.id].orEmpty()
        for (candidate in candidates) {
            if (candidate.isNullOrBlank()) continue
            list.firstOrNull { it.modelId == candidate }?.let { return it }
        }
        return list.firstOrNull()
    }

    /** Global choice: prefs.defaultProfileId, else the first profile; its preferred/default/first model. */
    private fun globalSelection(
        profiles: List<ApiProfile>,
        models: Map<String, List<ModelInfo>>,
    ): Pair<String?, String?> {
        val profile = profiles.firstOrNull { it.id == prefs.defaultProfileId } ?: profiles.firstOrNull()
            ?: return null to null
        val model = pickModel(profile, listOf(preferredModelByProfile[profile.id], profile.defaultModelId), models)
        return profile.id to model?.modelId
    }

    /**
     * Conversation override first (its profile and model), then the global choice when the
     * conversation has no profile or that profile is gone. A missing model falls back to the
     * profile's preferred/default/first model.
     */
    private fun effectiveSelection(
        conversation: Conversation?,
        profiles: List<ApiProfile>,
        models: Map<String, List<ModelInfo>>,
    ): Pair<String?, String?> {
        if (conversation != null) {
            val profile = profiles.firstOrNull { it.id == conversation.profileId }
            if (profile != null) {
                val model = pickModel(
                    profile,
                    listOf(conversation.modelId, preferredModelByProfile[profile.id], profile.defaultModelId),
                    models,
                )
                if (model != null) return profile.id to model.modelId
            }
        }
        return globalSelection(profiles, models)
    }

    private fun labelFor(
        profileId: String?,
        modelId: String?,
        models: Map<String, List<ModelInfo>>,
    ): String? {
        if (profileId == null || modelId == null) return null
        val info = models[profileId].orEmpty().firstOrNull { it.modelId == modelId }
        val label = info?.displayName?.takeIf { it.isNotBlank() } ?: modelId
        return label
    }

    private fun normalizedLeaf(conversation: Conversation, messages: List<MessageNode>): String? {
        if (messages.isEmpty()) return null
        return ConversationTree.activePath(messages, conversation.activeLeafId).lastOrNull()?.id
            ?: ConversationTree.activePath(messages, null).lastOrNull()?.id
    }

    // ---------------------------------------------------------------------------------
    // Generation pipeline
    // ---------------------------------------------------------------------------------

    private fun legacyBusy(): Boolean {
        val job = generationJob
        return activeRun != null || (job != null && !job.isCompleted)
    }

    /** TEMP stays exclusive; ordinary first-draft reservations use the registry. */
    private fun isBusy(): Boolean = legacyBusy() || ordinaryBindings.isNotEmpty() || firstDraftBinding != null

    private fun visibleFirstDraftBinding(): FirstDraftBinding? =
        firstDraftBinding?.takeIf {
            visibleTarget() == null && it.ordinary == null &&
                draftSession.isCurrent(it.reservation.attempt.draftToken)
        }

    private fun visiblePreparation(): CompletableDeferred<Boolean>? =
        ordinaryBinding(visibleTarget())?.prepared ?: visibleFirstDraftBinding()?.prepared

    private fun unboundCommittedTarget(target: ChatTarget?): Boolean =
        target is ChatTarget.Persisted &&
            firstDraftBinding?.let { it.ordinary == null && it.committedPlaceholder?.conversationId == target.id } == true

    private fun ordinaryBinding(target: ChatTarget?): OrdinaryBinding? =
        if (target is ChatTarget.Persisted) ordinaryBindings.values.firstOrNull { it.identity.target == target }
        else null

    private fun runFor(target: ChatTarget?): StreamingRun? =
        ordinaryBinding(target)?.run ?: activeRun?.takeIf { it.identity.target == target }

    private fun visibleRun(): StreamingRun? = runFor(visibleTarget())

    private fun visibleBusy(): Boolean = legacyBusy() ||
        ordinaryBinding(visibleTarget()) != null || visibleFirstDraftBinding() != null ||
        unboundCommittedTarget(visibleTarget())

    private fun ordinaryStates(): List<ConversationRunState> {
        val states = ordinaryRegistry.states()
        val known = states.mapTo(HashSet()) { it.identity }
        // A cancelled queued job can still be saving its terminal placeholder.
        // It no longer occupies queue capacity, but its own conversation stays busy.
        return states + ordinaryBindings.values.filter { it.identity !in known }.map {
            ConversationRunState(it.identity, ConversationRunPhase.CANCELLING)
        }
    }

    private fun dispatchOrdinaryTickets(initial: List<ConversationRunWork<Unit>>) {
        val tickets = ArrayDeque(initial)
        while (tickets.isNotEmpty()) {
            val ticket = tickets.removeFirst()
            val binding = ordinaryBindings[ticket.identity]
            if (binding == null) {
                // A stale ticket cannot start a request or occupy a slot forever.
                tickets.addAll(ordinaryRegistry.complete(ticket.identity).started)
            } else if (binding.gate.admitted(ticket.identity) != null) {
                binding.ready.complete(Unit)
            }
        }
    }

    private fun cancelOrdinary(binding: OrdinaryBinding, explicitUserStop: Boolean = true) {
        val decision = ordinaryRegistry.cancel(binding.identity)
        if (decision == RunCancelResult.CANCEL_RUNNING || decision == RunCancelResult.CANCELLED_QUEUED) {
            if (explicitUserStop) binding.explicitUserStop = true
            binding.gate.cancel(binding.identity)
            binding.run?.memoryToolSession?.revoke()
            binding.run?.stopRequested = true
            binding.job?.cancel()
            publish()
        }
    }

    /**
     * Only existing persisted conversations enter the multi-run registry.
     * Reserve before touching any draft, attachment, or durable message.
     */
    private fun startExistingOrdinary(command: OrdinaryCommand, actionNanos: Long): Boolean =
        startProtectedGeneration { createExistingOrdinary(command, RequestTrace(actionNanos)) }

    private fun createExistingOrdinary(command: OrdinaryCommand, trace: RequestTrace): Job? {
        val target = visibleTarget() as? ChatTarget.Persisted ?: return null
        if (legacyBusy()) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_run_legacy_wait)))
            return null
        }
        if (ordinaryBinding(target) != null || unboundCommittedTarget(target) || target.id in pendingDeletes) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_run_already_busy)))
            return null
        }
        if (!screenForeground) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_run_foreground_required)))
            return null
        }
        val identity = RunIdentity(target, UUID.randomUUID().toString())
        val admission = OrdinaryRunAdmission.capture(identity, command, ::visibleTarget, { baseState }, ::visibleDraft)
            ?: run {
                showNoticeAsync(ChatNotice(NoticeKind.ERROR, str(R.string.chat_run_request_stale)))
                return null
            }
        val result = ordinaryRegistry.submit(identity, Unit)
        if (result is RunAdmission.Rejected) {
            val resource = when (result.reason) {
                RunAdmissionRejection.QUEUE_FULL -> R.string.chat_run_queue_full
                RunAdmissionRejection.DISPATCH_PAUSED -> R.string.chat_run_foreground_required
                RunAdmissionRejection.ALREADY_BUSY -> R.string.chat_run_already_busy
                RunAdmissionRejection.TEMPORARY_TARGET -> R.string.chat_run_request_stale
            }
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(resource)))
            return null
        }
        val binding = OrdinaryBinding(identity, admission, trace)
        val captured = admission.snapshot()
        binding.memoryToolIntent = captureMemoryToolIntent(
            target, visibleDraft().token, captured.searchMode, captured.profileId, captured.model,
        )
        ordinaryBindings[identity] = binding
        if (result is RunAdmission.Started) dispatchOrdinaryTickets(listOf(result.work))
        // Enter the coroutine's try/finally before any possible cancellation;
        // a cancelled LAZY job could otherwise leak a registry reservation.
        return viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { runOrdinaryGeneration(binding) }
    }

    private fun startFirstDraft(command: OrdinaryCommand.Send, actionNanos: Long): Boolean =
        startProtectedGeneration { createFirstDraft(command, RequestTrace(actionNanos)) }

    private fun createFirstDraft(command: OrdinaryCommand.Send, trace: RequestTrace): Job? {
        if (visibleTarget() != null) return null
        if (legacyBusy()) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_run_legacy_wait)))
            return null
        }
        if (firstDraftBinding != null) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_run_already_busy)))
            return null
        }
        if (!screenForeground) {
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(R.string.chat_run_foreground_required)))
            return null
        }
        val assistantId = UUID.randomUUID().toString()
        val attempt = FirstDraftAttempt(
            attemptId = UUID.randomUUID().toString(), draftToken = command.draft.token,
            draftRevision = command.draft.revision, candidateConversationId = UUID.randomUUID().toString(),
            runId = assistantId, userMessageId = UUID.randomUUID().toString(), assistantMessageId = assistantId,
        )
        val admission = FirstDraftAdmission.capture(attempt, command, ::visibleTarget, { baseState }, ::visibleDraft)
            ?: run {
                showNoticeAsync(ChatNotice(NoticeKind.ERROR, str(R.string.chat_run_request_stale)))
                return null
            }
        val decision = ordinaryRegistry.reserveFirstDraft(attempt, Unit)
        if (decision is FirstDraftReservationDecision.Rejected) {
            val resource = when (decision.reason) {
                RunAdmissionRejection.QUEUE_FULL -> R.string.chat_run_queue_full
                RunAdmissionRejection.DISPATCH_PAUSED -> R.string.chat_run_foreground_required
                RunAdmissionRejection.ALREADY_BUSY -> R.string.chat_run_already_busy
                RunAdmissionRejection.TEMPORARY_TARGET -> R.string.chat_run_request_stale
            }
            showNoticeAsync(ChatNotice(NoticeKind.INFO, str(resource)))
            return null
        }
        val reserved = decision as FirstDraftReservationDecision.Reserved
        val birth = FirstDraftBinding(reserved.reservation, admission, trace)
        val captured = admission.snapshot()
        if (captured != null) birth.memoryToolIntent = captureMemoryToolIntent(
            null, attempt.draftToken, captured.searchMode, captured.profileId, captured.model,
        )
        firstDraftBinding = birth
        return viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { runFirstDraftGeneration(birth) }
    }

    private fun cancelFirstDraftBinding(birth: FirstDraftBinding, explicitUserStop: Boolean = true) {
        if (firstDraftBinding !== birth || birth.ordinary != null || birth.cancelled) return
        val cancellation = ordinaryRegistry.cancelFirstDraft(birth.reservation)
        if (cancellation == RunCancelResult.CANCEL_RUNNING || cancellation == RunCancelResult.CANCELLED_QUEUED) {
            if (explicitUserStop) birth.explicitUserStop = true
            birth.cancelled = true
            birth.job?.cancel()
            publish()
        }
    }

    private fun captureMemoryToolIntent(
        target: ChatTarget?, draftToken: String?, mode: SearchMode,
        profileId: String, model: ModelInfo,
    ): MemoryToolIntent? {
        val recipient = baseState.profiles.firstOrNull { it.id == profileId }
            ?.let { MemoryRecipient.from(it, model.modelId) }
        return container.memoryPrivacy.captureToolIntent(
            target, draftToken, mode, model.capabilities().tools, recipient,
        )
    }

    private suspend fun runFirstDraftGeneration(birth: FirstDraftBinding) {
        birth.job = currentCoroutineContext()[Job]
        val token = birth.reservation.attempt.draftToken
        fun navigationSafe(): Boolean = !draftSession.isCurrent(token)
        try {
            val run = try {
                stateMutex.withLock {
                    val first = birth.admission?.snapshot() ?: return@withLock null
                    if (firstDraftBinding !== birth || birth.cancelled || visibleTarget() != null ||
                        !draftSession.isCurrent(token) || baseState.conversation != null
                    ) return@withLock null
                    withContext(NonCancellable) {
                        prepareSendLocked(first.command.draft, first.command.pendingIds, birth = birth)
                    }
                }
            } finally {
                birth.admission = null
                birth.prepared.complete(navigationSafe())
                birth.ordinary?.prepared?.complete(true)
                if (firstDraftBinding === birth && birth.ordinary != null) firstDraftBinding = null
                publish()
            } ?: return
            val ordinary = birth.ordinary ?: return
            collectPreparedOrdinary(ordinary, run)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            birth.ordinary?.run?.let {
                if (it.error == null) it.error = ChatEvent.Error(ChatErrorKind.UNKNOWN, detail = str(R.string.chat_error_unexpected))
            }
            if (birth.ordinary?.run == null) withContext(NonCancellable) {
                stateMutex.withLock {
                    if (visibleFirstDraftBinding() === birth || unboundCommittedTarget(visibleTarget())) {
                        showTurnSaveNotice(R.string.chat_error_unexpected)
                    }
                }
            }
        } finally {
            val cancelled = birth.cancelled || !currentCoroutineContext().isActive ||
                birth.ordinary?.gate?.permit?.revoked == true || birth.ordinary?.run?.stopRequested == true
            withContext(NonCancellable) {
                birth.admission = null
                birth.prepared.complete(navigationSafe())
                try {
                    val ordinary = birth.ordinary
                    if (ordinary != null) {
                        ordinary.prepared.complete(true)
                        settleOrdinaryBinding(ordinary, cancelled)
                    } else {
                        try {
                            // A cancellation can race the real atomic commit. If
                            // it saved the turn, terminalize its exact placeholder
                            // instead of creating a new dispatchable reservation.
                            birth.committedPlaceholder?.let {
                                val cause = ChatLifecyclePolicy.ordinaryEnd(cancelled, birth.explicitUserStop)
                                finishUnregisteredOrdinary(
                                    it, cause == OrdinaryEndCause.USER_STOP,
                                    if (birth.generationSaveFailed) str(R.string.chat_generation_birth_save_failed) else null,
                                    writer = birth.job,
                                )
                            }
                        } finally {
                            dispatchOrdinaryTickets(ordinaryRegistry.settleFirstDraft(birth.reservation).started)
                        }
                    }
                } finally {
                    if (firstDraftBinding === birth) firstDraftBinding = null
                    publish()
                }
            }
        }
    }

    private suspend fun prepareCapturedOrdinary(binding: OrdinaryBinding): StreamingRun? =
        stateMutex.withLock {
            val admission = binding.admission ?: return@withLock null
            val captured = admission.snapshot()
            if (binding.gate.permit.revoked || ordinaryBindings[binding.identity] !== binding) return@withLock null
            // Navigation waits for prepared signal outside this lock. In case
            // of any stale UI/branch or attachment change, fail closed without
            // consuming a different composer's draft.
            if (visibleTarget() != binding.identity.target ||
                baseState.conversation?.activeLeafId != captured.conversation.activeLeafId ||
                baseState.allMessages != captured.nodes
            ) {
                if (visibleTarget() == binding.identity.target) {
                    baseState = baseState.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_run_request_stale)))
                    publish()
                }
                return@withLock null
            }
            withContext(NonCancellable) {
                when (val command = captured.command) {
                    is OrdinaryCommand.Send -> prepareSendLocked(command.draft, command.pendingIds, captured, binding)
                    is OrdinaryCommand.Regenerate -> prepareRegenerateLocked(command.sourceId, captured, binding)
                    is OrdinaryCommand.Edit -> prepareEditAndResendLocked(command.sourceId, command.newText, captured, binding)
                }
            }
        }

    private suspend fun runOrdinaryGeneration(binding: OrdinaryBinding) {
        val identity = binding.identity
        binding.job = currentCoroutineContext()[Job]
        val attemptedToken = (binding.admission?.snapshot()?.command as? OrdinaryCommand.Send)?.draft?.token
        fun navigationSafe(): Boolean =
            attemptedToken == null || !draftSession.isCurrent(attemptedToken)
        try {
            val run = try {
                prepareCapturedOrdinary(binding)
            } finally {
                // The prepared request already owns its fitted wire input; do
                // not retain a full raw message-tree snapshot in the queue.
                binding.admission = null
                binding.prepared.complete(navigationSafe())
            } ?: return
            collectPreparedOrdinary(binding, run)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            binding.run?.let {
                if (it.error == null) it.error = ChatEvent.Error(ChatErrorKind.UNKNOWN, detail = str(R.string.chat_error_unexpected))
            }
            if (binding.run == null) withContext(NonCancellable) {
                stateMutex.withLock {
                    if (visibleTarget() == identity.target) {
                        baseState = baseState.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_unexpected)))
                        publish()
                    }
                }
            }
        } finally {
            val cancelled = !currentCoroutineContext().isActive || binding.run?.stopRequested == true ||
                binding.gate.permit.revoked
            withContext(NonCancellable) {
                binding.admission = null
                binding.prepared.complete(navigationSafe())
                settleOrdinaryBinding(binding, cancelled)
            }
        }
    }

    private suspend fun collectPreparedOrdinary(binding: OrdinaryBinding, run: StreamingRun) {
        if (run.error != null) return
        run.requestTrace?.markPrepared()
        if (binding.gate.prepared(binding.identity, run) != null) binding.ready.complete(Unit)
        binding.ready.await()
        ordinaryForeground.first { it }
        requireRunDispatch(run)
        if (run.error != null) return
        // Keep one turn clock through local admission and every model attempt.
        // Actual RequestStarted is still the sole live STREAMING transition.
        run.requestTrace?.markReady()
        publish()
        collectStream(run)
    }

    private suspend fun settleOrdinaryBinding(binding: OrdinaryBinding, cancelled: Boolean) {
        val identity = binding.identity
        binding.gate.cancel(identity)
        try {
            val cause = ChatLifecyclePolicy.ordinaryEnd(cancelled, binding.explicitUserStop)
            val run = binding.run
            if (run != null) {
                if (cause == OrdinaryEndCause.INTERRUPTED) run.error = ChatEvent.Error(
                    ChatErrorKind.UNKNOWN, detail = str(R.string.chat_run_saved_recover),
                    retryable = false, interrupted = true,
                )
                finishRun(run, cause == OrdinaryEndCause.USER_STOP)
            } else binding.committedPlaceholder?.let {
                finishUnregisteredOrdinary(it, cause == OrdinaryEndCause.USER_STOP, writer = binding.job)
            }
        } finally {
            binding.run?.let { messageRuns.remove(it.messageId) }
            if (ordinaryBindings[identity] === binding) {
                ordinaryBindings.remove(identity)
                if (ordinaryRegistry.ownsActive(identity)) {
                    dispatchOrdinaryTickets(ordinaryRegistry.complete(identity).started)
                } else {
                    ordinaryRegistry.cancel(identity)
                }
            }
            publish()
        }
    }

    /** Store only identity, not a new payload. Restoration may never reuse
     * these old ids, and recovery cannot execute while its old writer lives. */
    private fun rememberUnsettledTerminal(assistant: MessageNode, writer: Job?) {
        val parent = assistant.parentId ?: return
        if (assistant.role != Role.ASSISTANT) return
        container.chatRecovery.noteUnsettled(writer ?: recoveryOwner, UnsettledOrdinaryRow(
            restoreWork.ownerEpoch, assistant.conversationId, assistant.id, parent,
        ))
    }

    /** A known committed but unregistered placeholder never authorizes HTTP. */
    private suspend fun finishUnregisteredOrdinary(
        placeholder: MessageNode, cancelled: Boolean, failureDetail: String? = null,
        writer: Job? = null,
    ) {
        val updated = placeholder.copy(
            status = if (cancelled) MessageStatus.CANCELLED else MessageStatus.INTERRUPTED,
            errorInfo = if (cancelled) null else failureDetail ?: str(R.string.chat_run_saved_recover),
            updatedAt = System.currentTimeMillis(),
        )
        val saved = io { conversationRepo.finishOrdinaryTurn(updated, onlyPending = true) }.getOrDefault(false)
        if (!saved) rememberUnsettledTerminal(updated, writer)
        val fresh = io { conversationRepo.getConversation(placeholder.conversationId) }.getOrNull()
        stateMutex.withLock {
            val current = baseState
            if (visibleTarget() == ChatTarget.Persisted(placeholder.conversationId)) {
                baseState = current.copy(
                    conversation = fresh ?: current.conversation,
                    allMessages = if (saved) replaceMessage(current.allMessages, updated) else current.allMessages,
                    conversations = if (fresh != null) upsertConversation(current.conversations, fresh) else current.conversations,
                    notice = when {
                        !saved -> ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save))
                        !cancelled && failureDetail != null -> ChatNotice(NoticeKind.ERROR, failureDetail)
                        !cancelled -> ChatNotice(NoticeKind.INFO, str(R.string.chat_run_saved_recover))
                        else -> current.notice
                    },
                )
            } else if (fresh != null) {
                baseState = current.copy(conversations = upsertConversation(current.conversations, fresh))
            }
            publish()
        }
    }

    private fun startGeneration(
        owner: ChatTarget.Temporary? = null,
        actionNanos: Long,
        prepare: suspend () -> StreamingRun?,
    ): Boolean = startProtectedGeneration { createTemporaryGeneration(owner, RequestTrace(actionNanos), prepare) }

    private fun createTemporaryGeneration(
        owner: ChatTarget.Temporary?,
        trace: RequestTrace,
        prepare: suspend () -> StreamingRun?,
    ): Job? {
        if (isBusy() || owner != temporaryTarget) return null
        if (owner != null && (!screenForeground || !temporarySession.canPrepare(owner))) return null
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) { runGeneration(owner, prepare) }
        temporaryGenerationOwner = owner
        temporaryLatencyTrace = trace
        temporarySearchPermit = DispatchPermit()
        generationJob = job
        return job
    }

    private fun startProtectedGeneration(prepare: () -> Job?): Boolean {
        val job = restoreWork.start(prepare) ?: return false
        job.start()
        publish()
        return true
    }

    private suspend fun runGeneration(owner: ChatTarget.Temporary?, prepare: suspend () -> StreamingRun?) {
        val self = currentCoroutineContext()[Job]
        try {
            val run = prepare()
            if (run != null) {
                run.requestTrace?.markPrepared()
                run.requestTrace?.markReady()
                collectStream(run)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val errorConversationId = baseState.conversation?.id
            withContext(NonCancellable) {
                stateMutex.withLock {
                    if (if (owner == null) {
                            temporaryTarget == null && baseState.conversation?.id == errorConversationId
                        } else {
                            temporaryTarget == owner
                        }
                    ) {
                        baseState = baseState.copy(
                            notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_unexpected)),
                        )
                        publish()
                    }
                }
            }
        } finally {
            val run = activeRun?.takeIf { it.job === self }
            val cancelled = !currentCoroutineContext().isActive || run?.stopRequested == true
            withContext(NonCancellable) {
                if (run != null) {
                    finishRun(run, cancelled)
                    if (activeRun === run) activeRun = null
                    messageRuns.remove(run.messageId)
                }
                if (generationJob === self) {
                    generationJob = null
                    temporaryGenerationOwner = null
                    temporaryLatencyTrace = null
                }
                publish()
                if (owner == null) {
                    val deletes = pendingDeletes.toList()
                    pendingDeletes.clear()
                    for (id in deletes) {
                        stateMutex.withLock { deleteLocked(id) }
                    }
                }
            }
        }
    }

    /** Re-check the owner's execution right before every new model/tool dispatch and late event. */
    private fun requireRunDispatch(run: StreamingRun) {
        val permitted = when (val owner = run.identity.target) {
            is ChatTarget.Temporary -> temporaryTarget == owner && temporarySession.mayDispatch(run.identity)
            is ChatTarget.Persisted -> if (run.managedOrdinary) {
                ordinaryBindings[run.identity]?.run === run &&
                    ordinaryRegistry.acceptsEvents(run.identity) && run.request.dispatchPermit?.revoked == false
            } else true
        }
        if (!permitted) {
            run.stopRequested = true
            throw CancellationException("The request was stopped.")
        }
    }

    private fun mayExecuteSearch(run: StreamingRun): Boolean =
        run.searchMode != SearchMode.OFF && !run.searchPermit.revoked &&
            run.memoryLease?.sensitiveGranted != true

    private fun searchPermissionError(): ChatEvent.Error = ChatEvent.Error(
        ChatErrorKind.INVALID_REQUEST, detail = "This turn did not authorize web search.",
        retryable = false,
    )

    private fun memoryToolPermissionError(): ChatEvent.Error = ChatEvent.Error(
        ChatErrorKind.INVALID_REQUEST, detail = str(R.string.chat_memory_tools_revoked),
        retryable = false,
    )

    private fun currentUserText(run: StreamingRun): String? = run.memoryQuery ?:
        run.request.messages.lastOrNull { it.role == "user" }?.content

    private fun memoryToolsFor(run: StreamingRun): List<ToolSpec> = run.memoryToolRound.offered(
        run.identity.target, run.searchMode, run.memoryToolsSupported,
        run.memoryToolSession?.let { it.isLive() && it.owns(run.identity) } == true,
        run.memoryProposalSource != null,
    )

    private suspend fun collectStream(run: StreamingRun) {
        try {
            requireRunDispatch(run)
            val memorySession = run.memoryToolSession
            if (memorySession != null && (!memorySession.isLive() || !memorySession.owns(run.identity))) {
                run.error = memoryToolPermissionError()
                return
            }
            val preparationStarted = System.nanoTime()
            var envelope = prepareToolRequest(run)
            run.requestTrace?.recordRequestPrepare(System.nanoTime() - preparationStarted)
            requireRunDispatch(run)
            var pendingSearch: SearchReplyRound? = null
            var attemptedToolRound = false
            var recoveringAnswer = false
            var memoryAccessRecorded = false
            while (true) {
                requireRunDispatch(run)
                if (memorySession != null) {
                    // A revoked tool turn may already carry memory-derived
                    // text or a paired result. Never silently downgrade and
                    // send that protected tail without its live authorization.
                    if (!memorySession.isLive() || !memorySession.owns(run.identity)) {
                        run.error = memoryToolPermissionError()
                        break
                    }
                }
                // Recompute the exact schemas each round. The two permissions
                // narrow independently. Fallback never reintroduces tools.
                val canSearch = run.webEligible && mayExecuteSearch(run)
                val required = run.searchMode == SearchMode.ON && !run.searchPermit.hasAdmittedFirst
                if (required && !canSearch) {
                    run.error = ChatEvent.Error(
                        ChatErrorKind.INVALID_REQUEST,
                        detail = str(if (run.memoryToolsSupported == false) R.string.memory_tools_status_unsupported
                            else R.string.chat_search_not_configured),
                        retryable = false,
                    )
                    break
                }
                val offered = if (run.toolFallback || recoveringAnswer) emptyList() else run.toolRouter.offered(
                    canSearch, required, memoryToolsFor(run),
                )
                val offersWeb = offered.any { it.name == WEB_SEARCH_TOOL_NAME }
                envelope = envelope.copy(
                    template = envelope.template.copy(tools = offered, requireToolCall = required && offersWeb),
                    prompt = envelope.prompt.copy(
                        searchMode = if (run.searchPermit.revoked) SearchMode.OFF else run.searchMode,
                        toolsEnabled = offersWeb, toolsExhausted = run.toolRouter.exhausted || recoveringAnswer,
                        answerOnly = recoveringAnswer,
                        searchAttempted = run.searchPermit.hasAdmittedFirst,
                    ),
                )
                run.toolsEnabled = run.toolsEnabled || offered.isNotEmpty()
                val fitStarted = System.nanoTime()
                val webRound = pendingSearch
                pendingSearch = null
                val fit = webRound?.fit(envelope) ?: FinalRequestBudget.fit(envelope)
                run.requestTrace?.addFit(System.nanoTime() - fitStarted)
                run.estimatedRequestTokens = fit.estimatedInputTokens
                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                val accepted = fit as? FitResult.Accepted
                val request = accepted?.request
                if (accepted != null) {
                    envelope = accepted.next
                    if (webRound != null) {
                        run.citationRegistry = webRound.registry
                        run.searchResults = webRound.retained
                        if (run.searchResults.isNotEmpty()) publish()
                    }
                    run.hasImages = run.hasImages || accepted.request.messages.any { it.images.isNotEmpty() }
                }
                val pendingCalls = ArrayList<WireToolCall>()
                // Only actual explicit OpenAI Chat reasoning_content from
                // this response may be echoed with this assistant tool call.
                val explicitToolReasoning = StringBuilder()
                val roundStart = run.content.length
                val textFilter = ToolMarkupFilter()
                val reasoningFilter = ToolMarkupFilter()
                fun display(buffer: StreamTextBuffer, visible: String) {
                    if (visible.isEmpty()) return
                    run.sawContentEvent = true
                    run.awaitingFirstContent = false
                    buffer.append(visible)
                    scheduleTicker(run)
                }
                var producedOutput = false
                var roundError: ChatEvent.Error? = null
                var roundEventCount = 0
                var roundStarted = false
                var roundPaused = false
                var roundFinish: ChatEvent.Finish? = null
                var toolEventCount = 0
                var malformedToolSequence = false
                requireRunDispatch(run)
                FinalRequestBudget.streamIfFit(fit, client::streamChat).collect { event ->
                    requireRunDispatch(run)
                    roundEventCount++
                    when (event) {
                        ChatEvent.DispatchPaused -> roundPaused = true
                        ChatEvent.RequestStarted -> {
                            roundStarted = true
                            run.awaitingFirstContent = false
                            if (run.managedOrdinary) {
                                ordinaryBindings[run.identity]?.takeIf { it.run === run }?.let { binding ->
                                    if (!binding.collecting) {
                                        // Actual provider admission, not queue promotion,
                                        // starts live rendering and durable STREAMING.
                                        binding.collecting = true
                                        scheduleTicker(run)
                                        publish()
                                    }
                                }
                            }
                            if (run.identity.target is ChatTarget.Persisted && !memoryAccessRecorded && accepted != null) {
                                memoryAccessRecorded = true
                                val ids = accepted.next.rankedMemories.map { it.id }
                                val accessedAt = System.currentTimeMillis()
                                if (ids.isNotEmpty()) restoreWork.launch {
                                    io { memoryRepo.recordAccess(ids, accessedAt) }
                                }
                            }
                        }
                        ChatEvent.FirstChunk -> run.sawDataEvent = true
                        is ChatEvent.TextDelta -> if (event.text.isNotEmpty()) {
                            producedOutput = true
                            display(run.content, textFilter.append(event.text))
                        }
                        is ChatEvent.ReasoningDelta -> if (event.text.isNotEmpty()) {
                            producedOutput = true
                            display(run.reasoning, reasoningFilter.append(event.text))
                            event.openAiToolReasoning?.let { explicitToolReasoning.append(it) }
                        }
                        is ChatEvent.UsageUpdated -> {
                            producedOutput = true
                            run.usage = addUsage(run.usage, event.usage)
                            // Coalesce presentation of actual counters,
                            // without scheduling a DB body checkpoint.
                            if (visibleRun() === run) schedulePresentationTicker(run)
                        }
                        is ChatEvent.Finish -> {
                            if (roundFinish != null) malformedToolSequence = true
                            roundFinish = event
                            run.finishReason = event.reason
                            run.terminalObserved = true
                        }
                        is ChatEvent.ToolCall -> {
                            if (event.calls.isNotEmpty()) {
                                producedOutput = true
                                toolEventCount++
                                if (roundFinish != null || toolEventCount > 1) malformedToolSequence = true
                                // Retain only enough to prove that the whole
                                // batch exceeds its cap. Never partly execute it.
                                val room = (MAX_TOOL_CALLS_PER_ROUND + 1 - pendingCalls.size).coerceAtLeast(0)
                                pendingCalls += event.calls.take(room)
                            }
                        }
                        is ChatEvent.SearchStarted, is ChatEvent.SearchResult, is ChatEvent.Citation -> {
                            producedOutput = true
                        }
                        is ChatEvent.Error -> {
                            roundError = event
                            run.error = event
                        }
                    }
                }
                requireRunDispatch(run)
                display(run.content, textFilter.finish())
                display(run.reasoning, reasoningFilter.finish())
                if (roundPaused) {
                    // Only our typed local denial, the exact never-admitted
                    // permit and a completely empty first round jointly prove
                    // there was no HTTP call. Never replay a provider failure,
                    // mixed event sequence, later tool round or uncertain call.
                    val permit = ordinaryBindings[run.identity]
                        ?.takeIf { it.run === run }
                        ?.gate?.permit
                    if (run.managedOrdinary && request != null && permit != null &&
                        request.dispatchPermit === permit && run.request.dispatchPermit === permit &&
                        !permit.revoked && !permit.hasAdmittedFirst && roundEventCount == 1 &&
                        roundError == null && run.error == null && !producedOutput &&
                        pendingCalls.isEmpty() && !run.toolFallback && !attemptedToolRound &&
                        !memoryAccessRecorded && run.content.isEmpty() && run.reasoning.isEmpty() &&
                        run.usage == null && run.finishReason == null &&
                        !run.sawDataEvent && !run.sawContentEvent && !run.searchAttempted
                    ) {
                        val waitStarted = System.nanoTime()
                        ordinaryForeground.first { it }
                        run.requestTrace?.addQueueWait(System.nanoTime() - waitStarted)
                        requireRunDispatch(run)
                        if (!permit.revoked && !permit.hasAdmittedFirst &&
                            ordinaryBindings[run.identity]?.gate?.permit === permit &&
                            run.request.dispatchPermit === permit
                        ) {
                            // Refit the same immutable envelope. This local
                            // pause never registered an HTTP attempt; keep its
                            // foreground wait in the separate turn queue metric.
                            continue
                        }
                    }
                    if (run.error == null) {
                        run.error = ChatEvent.Error(
                            ChatErrorKind.UNKNOWN, detail = str(R.string.chat_error_unexpected), retryable = false,
                        )
                    }
                    break
                }
                // A rejected fit emitted a local CONTEXT_LENGTH; no opener was
                // invoked, and there is no actual request to retry or run tools from.
                if (request == null) break
                val error = roundError
                if (error != null && ToolFallbackPolicy.allows(
                        hasTools = request.tools.isNotEmpty(),
                        required = request.requireToolCall || run.searchMode == SearchMode.ON,
                        attempted = run.toolFallback || attemptedToolRound,
                        stopped = run.stopRequested,
                        producedOutput = producedOutput,
                        invalidRequest = error.kind == ChatErrorKind.INVALID_REQUEST,
                        httpCode = error.httpCode,
                        detail = error.detail,
                        interrupted = error.interrupted,
                    )
                ) {
                    run.toolFallback = true
                    run.error = null
                    run.finishReason = null
                    run.terminalObserved = false
                    warnSearch(
                        run, if (memorySession != null) R.string.chat_memory_tools_auto_fallback
                            else R.string.chat_tools_auto_fallback, openSettings = false,
                    )
                    val prompt = envelope.prompt.copy(
                        localTime = runtimeTime(), toolsEnabled = false, toolsRejected = true,
                    )
                    val fallback = if (memorySession != null) {
                        // Memory tools are optional and not web search. Keep
                        // the exact privacy guard even on a no-tool fallback.
                        request.copy(tools = emptyList(), requireToolCall = false)
                    } else RuntimePromptAssembly.withoutRejectedTools(request, prompt)
                    envelope = envelope.copy(template = fallback.copy(messages = emptyList()), prompt = prompt)
                    run.requestTrace?.nextAttempt(LatencyAttemptKind.TOOL_FALLBACK)
                    run.toolsEnabled = false
                    continue
                }
                if (run.error != null || run.stopRequested) break
                val assistantText = run.content.substring(roundStart)
                val toolReasoning = explicitToolReasoning.toString().takeIf { it.isNotEmpty() }
                val batch = when (val decision = run.toolRouter.decide(
                    request, run.searchMode, pendingCalls, roundFinish,
                    !run.stopRequested && (roundStarted || pendingCalls.isEmpty()), malformedToolSequence,
                    mayExecuteSearch(run) && run.webEligible, run.searchPermit.hasAdmittedFirst,
                ) { local ->
                    if (memorySession == null) MemoryToolRoundDecision.Rejected(memoryToolPermissionError())
                    else run.memoryToolRound.decide(
                        request, run.identity.target, run.searchMode, run.memoryToolsSupported,
                        memorySession.isLive() && memorySession.owns(run.identity), run.memoryProposalSource != null,
                        local, roundFinish, error, !run.stopRequested && roundStarted, malformedToolSequence,
                    ) { raw ->
                        val proposal = MemoryProposalRequest.parse(raw)
                        proposal != null && (proposal.targetRef == null ||
                            memorySession.resolveTarget(proposal.targetRef) != null)
                    }
                }) {
                    TurnDecision.Complete -> {
                        // Text resembling a call has no execution authority. Only
                        // after a genuine, completed search can we use the already
                        // fitted tool exchange for one final, tool-free answer.
                        if ((textFilter.removed || reasoningFilter.removed) && assistantText.isBlank() &&
                            run.terminalObserved && run.finishReason?.trim()?.lowercase().orEmpty() in
                                setOf("", "stop", "end_turn", "stop_sequence", "completed")) {
                            if (!recoveringAnswer && attemptedToolRound && roundStarted &&
                                run.searchPermit.hasAdmittedFirst && run.searchResults.isNotEmpty() &&
                                mayExecuteSearch(run)) {
                                recoveringAnswer = true
                                run.requestTrace?.nextAttempt(LatencyAttemptKind.MODEL_CONTINUATION)
                                run.finishReason = null
                                run.terminalObserved = false
                                continue
                            }
                            run.toolMarkupWithoutAnswer = true
                            run.error = ChatEvent.Error(ChatErrorKind.INVALID_REQUEST,
                                detail = str(R.string.chat_tool_text_without_answer), retryable = false)
                            break
                        }
                        if (run.queryWithheld && !run.searchPermit.hasAdmittedFirst && run.searchWarning == null) {
                            warnSearch(run, R.string.chat_search_terms_restricted, openSettings = false)
                        } else if (run.searchWarning == null && mayExecuteSearch(run)) {
                            run.searchDiagnostics.message(run.searchResults, run.freeSearchUsed)?.let { message ->
                                warnSearch(run, message, openSettings = SearchTurnDiagnostics.opensSettings(message) || run.bingRetried.get(),
                                    kind = NoticeKind.INFO)
                            }
                        }
                        break
                    }
                    is TurnDecision.Rejected -> {
                        run.error = if (run.queryWithheld && !run.searchPermit.hasAdmittedFirst) {
                            ChatEvent.Error(ChatErrorKind.INVALID_REQUEST, str(R.string.chat_search_terms_restricted),
                                retryable = false)
                        } else decision.error
                        break
                    }
                    is TurnDecision.Approved -> decision
                }
                attemptedToolRound = true
                requireRunDispatch(run)
                val local = if (batch.memory == null) emptyList()
                    else executeMemoryToolRound(run, request, batch.memory) ?: break
                requireRunDispatch(run)
                if (run.error != null) break
                val external = if (batch.searches.isEmpty()) emptyList() else {
                    if (!mayExecuteSearch(run)) { run.error = searchPermissionError(); break }
                    executeWebRound(run, batch.searches).also { pendingSearch = it }.initial()
                }
                requireRunDispatch(run)
                if (run.error != null) break
                if (batch.searches.isNotEmpty() && !mayExecuteSearch(run)) {
                    run.error = searchPermissionError()
                    break
                }
                // A mandatory explicit link read may be refused locally, before
                // any HTTP admission. Retrying it can neither change the user's
                // grant nor authorize an index search. Preserve the real gate.
                if (batch.searches.isNotEmpty() && run.searchMode == SearchMode.ON &&
                    run.requestedPage != null && !run.searchPermit.hasAdmittedFirst
                ) {
                    val issue = run.searchDiagnostics.linkIssue ?: if (run.queryWithheld)
                        R.string.chat_search_terms_restricted else R.string.aggregate_link_unavailable
                    val detail = str(issue)
                    run.blockedLinkNotice = ChatNotice(NoticeKind.INFO, detail,
                        if (SearchTurnDiagnostics.opensSettings(issue)) NoticeAction.OPEN_SEARCH_SETTINGS else null)
                    run.error = ChatEvent.Error(ChatErrorKind.INVALID_REQUEST, detail = detail, retryable = false)
                    break
                }
                val next = run.toolRouter.continuation(
                    batch, assistantText, toolReasoning, local, external,
                    !run.stopRequested && (memorySession == null || memorySession.owns(run.identity)),
                )
                if (next == null) {
                    run.error = memoryToolPermissionError()
                    break
                }
                val appendSize = pendingCalls.size + 1
                val hasPrefix = next.messages.size == request.messages.size + appendSize &&
                    next.messages.take(request.messages.size) == request.messages
                val appended = if (hasPrefix) next.messages.drop(request.messages.size) else emptyList()
                val complete = appended.size == appendSize &&
                    appended.first().role == "assistant" && appended.first().toolCalls == pendingCalls &&
                    pendingCalls.zip(appended.drop(1)).all { (call, result) ->
                        result.role == "tool" && result.toolCallId == call.id && result.toolName == call.name
                    }
                if (!complete) {
                    run.error = ChatEvent.Error(
                        ChatErrorKind.UNKNOWN, detail = "The tool exchange could not be assembled completely.",
                    )
                    break
                }
                envelope = envelope.copy(
                    template = next.copy(messages = emptyList()),
                    protectedToolTail = envelope.protectedToolTail + appended,
                )
                run.requestTrace?.nextAttempt(
                    if (batch.searches.isEmpty()) LatencyAttemptKind.MODEL_CONTINUATION else LatencyAttemptKind.SEARCH_FOLLOWUP,
                )
                run.finishReason = null
                run.terminalObserved = false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // The client reports network failures as ChatEvent.Error; this is a safety net.
            if (run.error == null) run.error = ChatEvent.Error(ChatErrorKind.UNKNOWN, detail = t.message)
        }
    }

    /** Only the exact live owner can contribute a presentation observation.
     * This callback is intentionally in-memory-only, including the draw path. */
    fun onLatencyPresentation(messageId: String, target: ChatTarget?, answer: Boolean, drawn: Boolean) {
        val run = runFor(target)?.takeIf { it.messageId == messageId } ?: return
        if (visibleTarget() != target || run.stopRequested || run.job?.isCancelled == true) return
        if (if (answer) run.content.isEmpty() else run.reasoning.isEmpty()) return
        run.requestTrace?.notePresentation(answer, drawn)
    }

    /** Compatibility for a caller that reports an actual answer binding. */
    fun onMessageRendered(messageId: String, target: ChatTarget? = visibleTarget()) {
        onLatencyPresentation(messageId, target, answer = true, drawn = false)
    }

    /**
     * Exposes the local web search as a model tool when search is enabled and configured.
     * Search snippets are returned as untrusted tool results, never as system instructions.
     */
    private suspend fun prepareToolRequest(run: StreamingRun): RequestEnvelope {
        val request = run.request
        val eligible = run.memoryToolsSupported != false &&
            TurnSearchPolicy.offer(run.searchMode, currentUserText(run))
        val settings = if (!eligible) {
            null
        } else {
            io { searchSettingsRepo.load() }.getOrNull()
        }
        val searchConfigured = settings?.let { it.isConfigured && !it.apiKeyUnreadable } == true
        val toolsEnabled = eligible && searchConfigured && mayExecuteSearch(run)
        run.webEligible = toolsEnabled
        run.authorizedSearchDestination = if (toolsEnabled) SearchDestinationGrant.capture(settings) else null
        val zh = run.memoryToolZh ?: (Locale.getDefault().language == "zh")
        val memories = loadRelevantMemories(run, zh)
        val memorySession = run.memoryToolSession
        // Charge the selected automatic background conservatively, once,
        // before local model queries. No duplicated disclosure budget.
        memorySession?.reserveAutomatic(memories)
        run.protectSearchTerms = memorySession != null || memories.isNotEmpty()
        val containsSensitive = memories.any { it.sensitivity == MemorySensitivity.SENSITIVE }
        val memoryGuard = memorySession?.requestGuard(containsSensitive) ?:
            if (memories.isNotEmpty()) run.memoryLease?.requestGuard(containsSensitive) else null
        if (settings?.apiKeyUnreadable == true) {
            warnSearch(run, R.string.settings_search_key_unreadable, openSettings = true)
        } else if (run.searchMode == SearchMode.ON && run.memoryToolsSupported == false) {
            warnSearch(run, R.string.memory_tools_status_unsupported, openSettings = false)
        } else if (run.searchMode == SearchMode.ON && !searchConfigured) {
            warnSearch(run, R.string.chat_search_not_configured, openSettings = true)
        }
        val promptContext = runtimePromptContext(run, toolsEnabled, zh)
        val template = request.copy(messages = emptyList(), memoryPrivacy = memoryGuard)
        return RequestEnvelope(
            template = template,
            // Older builds could persist textual call syntax. Do not teach
            // the model to repeat it. Leave the database and user text alone.
            history = request.messages.map { item ->
                if (item.role != "assistant" || !item.content.contains("DSML", ignoreCase = true)) item
                else item.copy(content = ToolMarkupFilter.historical(item.content) {
                    str(R.string.chat_tool_text_without_answer)
                })
            },
            prompt = promptContext,
            rankedMemories = memories,
            protectedToolTail = emptyList(),
            maxInputTokens = run.maxInputTokens,
        )
    }

    /**
     * Select immutable ranked, scoped memories using the original parent-user
     * question. Final fitting decides which are actually attached to a request.
     */
    private suspend fun loadRelevantMemories(run: StreamingRun, zh: Boolean): List<MemoryItem> {
        if (run.identity.target !is ChatTarget.Persisted) return emptyList()
        val lease = run.memoryLease ?: return emptyList()
        if (!lease.mayRead()) return emptyList()
        val query = run.memoryQuery?.takeIf { it.isNotBlank() } ?: return emptyList()
        val now = System.currentTimeMillis()
        val scopes = MemoryRetrieval.scopesFor(run.conversationId, run.request.profile.id)
        val terms = MemoryRetrieval.queryTerms(query)
        val memories = io { memoryRepo.retrievalCandidates(scopes, now, terms) }.getOrNull()
            ?: return emptyList()
        if (!lease.mayRead()) return emptyList()
        return MemoryRetrieval.select(
            scopes,
            memories,
            query,
            now,
            budgets = run.memoryToolBudgets ?: prefs.memoryBudgets(),
            zh = zh,
            allowSensitive = lease.maySendSensitive(),
        )
    }

    /**
     * Tells the model what the client knows but the conversation history does not:
     * current time, model name, budget/trimming, and whether web search is actually
     * available as a tool. Kept short; localized for zh/en UI locales.
     */
    private fun runtimeTime(): String = ZonedDateTime.now().format(
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm EEEE zzz", Locale.getDefault()),
    )

    private fun runtimePromptContext(
        run: StreamingRun,
        toolsEnabled: Boolean,
        zh: Boolean,
    ): RuntimePromptContext = RuntimePromptContext(
        localTime = runtimeTime(),
        modelId = run.request.modelId,
        maxInputTokens = run.maxInputTokens,
        estimatedInputTokens = run.estimatedInputTokens,
        remainingInputTokens = run.contextRemainingTokens,
        droppedCount = run.contextDroppedCount,
        droppedSummary = run.droppedSummary,
        memoryPrompt = null,
        searchMode = run.searchMode,
        toolsEnabled = toolsEnabled,
        zh = zh,
        outputLimitTokens = run.outputLimitTokens,
        automaticOutput = run.automaticOutput,
    )

    /**
     * Local model tool dispatcher: no arbitrary functions, external search,
     * direct memory writes or model-issued approval. Result refs are joined
     * to the exact call before the real provider guard admits their response.
     */
    private suspend fun executeMemoryToolRound(
        run: StreamingRun, request: ChatRequest, approved: MemoryToolRoundDecision.Approved,
    ): List<String>? {
        val session = run.memoryToolSession ?: return null
        val permit = request.dispatchPermit ?: return null
        val outcomes = ArrayList<String>(approved.calls.size)
        for (call in approved.calls) {
            requireRunDispatch(run)
            if (!run.managedOrdinary || permit !== run.request.dispatchPermit || !permit.hasAdmittedFirst ||
                permit.revoked || !session.isLive() || !session.owns(run.identity)
            ) {
                run.error = memoryToolPermissionError()
                return null
            }
            when (call) {
                is AuthorizedMemoryCall.Search -> {
                    run.memoryLookups++
                    val outcome = session.search(call.query)
                    requireRunDispatch(run)
                    if (!outcome.accepted || !session.isLive() || !session.owns(run.identity) ||
                        !session.bindSearchResult(call.call.id, outcome)
                    ) {
                        run.error = memoryToolPermissionError()
                        return null
                    }
                    outcomes += outcome.content
                }
                is AuthorizedMemoryCall.Propose -> {
                    val source = run.memoryProposalSource
                    val proposal = MemoryProposalRequest.parse(call.call.arguments)
                    if (source == null || proposal == null) {
                        run.error = memoryToolPermissionError()
                        return null
                    }
                    val updateTarget = proposal.targetRef?.let(session::resolveTarget)
                    if (proposal.targetRef != null && updateTarget == null) {
                        run.error = memoryToolPermissionError()
                        return null
                    }
                    run.memoryProposals++
                    val result = container.memoryProposals.enqueue(run.identity, session, permit, source, proposal, updateTarget)
                    requireRunDispatch(run)
                    if (!session.isLive() || !session.owns(run.identity)) {
                        run.error = memoryToolPermissionError()
                        return null
                    }
                    outcomes += result.wireContent()
                }
            }
        }
        return outcomes
    }

    private suspend fun executeWebRound(
        run: StreamingRun, approved: List<AuthorizedSearchCall>,
    ): SearchReplyRound {
        requireRunDispatch(run)
        run.searching = true
        publish()
        val outcomes: List<WebOutcome>
        val started = System.nanoTime()
        try {
            outcomes = coroutineScope {
                approved.map { search -> async { executeToolCall(run, search) } }.awaitAll()
            }
        } finally {
            // This separate actual enqueue permit distinguishes a real search
            // attempt from a provider's requested call or local denial.
            run.searchAttempted = run.searchPermit.hasAdmittedFirst
            run.searching = false
            publish()
        }
        requireRunDispatch(run)
        if (!mayExecuteSearch(run)) return SearchReplyRound(approved, outcomes.map { deniedSearchOutcome() },
            run.searchResults, run.citationRegistry, run.sourceLimit)
        // awaitAll preserves call order. Assign citations here, never in a
        // racing HTTP callback, and never send an ID the UI cannot render.
        run.searchElapsedMs += ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        return SearchReplyRound(approved, outcomes, run.searchResults, run.citationRegistry, run.sourceLimit)
    }

    private fun deniedSearchOutcome(): WebOutcome = WebOutcome(
        content = SearchPrompt.toolFailure(
            query = "", source = "client", latencyMs = 0L,
            status = SearchPrompt.Status.ERROR,
            message = "The request did not authorize web search.",
        ),
        results = emptyList(),
    )

    private suspend fun executeToolCall(
        run: StreamingRun, search: AuthorizedSearchCall, originalQuery: String? = null,
        previousCandidates: Int = 0, firstStarted: Long? = null,
    ): WebOutcome {
        requireRunDispatch(run)
        if (!mayExecuteSearch(run)) return deniedSearchOutcome()
        // Resolve a pasted page only from the immutable user node for this turn.
        // Do not send the link or its path to a search index, even when a model
        // puts it into the ordinary search field instead of setting read_link.
        val link = search.readLink || run.requestedPage != null
        val query = when {
            link && (!search.readLink || search.query.equals("summary", true)) -> "summary"
            TurnSearchPolicy.includesUrl(search.query) -> null
            else -> TurnSearchPolicy.publicQuery(search.query, run.memoryQuery, run.protectSearchTerms)
        }
        val filterWithheld = run.protectSearchTerms && search.containsUngroundedFilters(run.memoryQuery)
        if (query == null || filterWithheld) {
            run.queryWithheld = true
            return WebOutcome(SearchPrompt.toolFailure(
                "", "client", 0L, SearchPrompt.Status.ERROR,
                "Private or ungrounded query withheld. Use only public words from the current user question.",
            ), emptyList())
        }
        val requestSettings = io { searchSettingsRepo.loadForRequest() }.getOrNull()
        val settings = requestSettings?.settings
        // Capture only the non-secret recipient when the tool is offered.
        // The currently loaded atomic settings/key pair must still match that
        // grant; do not use an edited provider for an already admitted turn.
        requireRunDispatch(run)
        if (run.authorizedSearchDestination?.permits(settings) != true) {
            run.searchPermit.revoke()
            run.error = ChatEvent.Error(
                ChatErrorKind.INVALID_REQUEST,
                detail = str(R.string.chat_search_recipient_changed),
                retryable = false,
            )
            if (settings?.apiKeyUnreadable == true) {
                warnSearch(run, R.string.settings_search_key_unreadable, openSettings = true)
            } else if (settings == null || !settings.isConfigured) {
                warnSearch(run, R.string.chat_search_not_configured, openSettings = true)
            }
            return deniedSearchOutcome()
        }
        if (settings?.apiKeyUnreadable == true) {
            warnSearch(run, R.string.settings_search_key_unreadable, openSettings = true)
            return WebOutcome(
                content = SearchPrompt.toolFailure(
                    query = query,
                    source = settings.adapter.name.lowercase(Locale.ROOT),
                    latencyMs = 0L,
                    status = SearchPrompt.Status.ERROR,
                    message = "The stored web search API key could not be used. Re-enter it in Search settings.",
                ),
                results = emptyList(),
            )
        }
        if (settings == null || !settings.isConfigured) {
            warnSearch(run, R.string.chat_search_not_configured, openSettings = true)
            return WebOutcome(
                content = SearchPrompt.toolFailure(
                    query = query,
                    source = "unconfigured",
                    latencyMs = 0L,
                    status = SearchPrompt.Status.ERROR,
                    message = "Web search is not configured on this device.",
                ),
                results = emptyList(),
            )
        }
        val key = requestSettings.apiKey
        if ((settings.adapter.requiresKey || settings.hasApiKey) && key == null) {
            warnSearch(run, R.string.chat_search_not_configured, openSettings = true)
            return WebOutcome(
                content = SearchPrompt.toolFailure(
                    query = query,
                    source = settings.adapter.name.lowercase(Locale.ROOT),
                    latencyMs = 0L,
                    status = SearchPrompt.Status.ERROR,
                    message = "The web search API key is missing.",
                ),
                results = emptyList(),
            )
        }
        val bing = settings.adapter == SearchAdapter.BING
        if (settings.adapter.fixedAnonymous) run.freeSearchUsed = true
        val options = if (link) "read_link=true" else search.filters.info()
        fun attemptKey(text: String) = if (link) options else text.trim().lowercase(Locale.ROOT) + "\n" + options
        if (!run.filteredQueries.add(attemptKey(query))) {
            return WebOutcome(SearchPrompt.toolFailure(
                query, settings.adapter.name.lowercase(Locale.ROOT), 0L, SearchPrompt.Status.EMPTY,
                "This query was already attempted. Use earlier evidence or explain what is unknown.",
            ), emptyList())
        }
        val source = settings.adapter.name.lowercase(Locale.ROOT)
        val started = firstStarted ?: System.nanoTime()
        return try {
            requireRunDispatch(run)
            if (!mayExecuteSearch(run)) return deniedSearchOutcome()
            val response = if (link) {
                searchClient.readUserPage(settings, query, run.requestedPage, search.filters,
                    run.request.dispatchPermit, run.searchPermit)
            } else if (search.filters.readSource != null) {
                searchClient.readCitation(settings, query, search.filters, run.searchResults,
                    run.citationRegistry, run.request.dispatchPermit, run.searchPermit)
            } else searchClient.searchWithQuery(settings, key, query, run.request.dispatchPermit,
                run.searchPermit, search.filters)
            requireRunDispatch(run)
            if (!mayExecuteSearch(run)) return deniedSearchOutcome()
            run.sourceLimit = maxOf(run.sourceLimit, settings.maxResults.coerceIn(1, 30))
            if (search.filters.readSource == null) run.searchCandidates += response.candidateCount ?: response.results.size
            if (response.candidateCount == null && search.filters.readSource == null) run.searchCountUnknown = true
            val raw = SearchPrompt.dedupeResults(response.results.mapNotNull { row ->
                SearchEvidence.publicUrl(row.url)?.let { row.copy(url = it) }
            })
            if (settings.adapter.fixedAnonymous) run.filteredQueries.add(attemptKey(response.executedQuery))
            requireRunDispatch(run)
            if (!mayExecuteSearch(run)) return deniedSearchOutcome()
            val latencyMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            // All calls resume on the run owner. Only one bounded retry per
            // turn, with the same endpoint grant, owner, key checks and permits.
            // Distinct questions can select different records in one public
            // dataset. Preserve both snippets, with one shared citation ID.
            val results = raw
            if (bing && !link && results.isEmpty() && originalQuery == null && !run.bingRetried.get()) {
                val retry = BingRss.refine(query)
                if (retry != null && attemptKey(retry) !in run.filteredQueries &&
                    run.bingRetried.compareAndSet(false, true)) {
                    return executeToolCall(run, search.copy(query = retry), originalQuery = query,
                        previousCandidates = response.candidateCount ?: 0, firstStarted = started)
                }
            }
            val candidates = response.candidateCount?.plus(previousCandidates)
            val citation = !link && search.filters.readSource != null
            val emptyReason = if (results.isEmpty())
                SearchPrompt.emptyReason(candidates, response.pageNotes, citation, link) else null
            run.searchDiagnostics.record(emptyReason, response.pageNotes, citation, link,
                explicitRead = search.filters.needContent || (search.filters.readPages ?: 0) > 0)
            WebOutcome("", results) { included, registry ->
                val reason = when {
                    included.isNotEmpty() -> null
                    results.isNotEmpty() -> "source_limit"
                    else -> emptyReason
                }
                SearchPrompt.toolResult(
                    query = originalQuery ?: query,
                    results = included,
                    executedQuery = response.executedQuery,
                    source = source,
                    latencyMs = latencyMs,
                    registry = registry,
                    limit = run.sourceLimit,
                    candidateCount = candidates,
                    reason = reason,
                    filters = options,
                    channels = response.channels,
                    pagesAttempted = response.pagesAttempted,
                    pageNotes = response.pageNotes,
                )
            }
        } catch (ce: CancellationException) {
            // Revoking only search must not be mistaken for cancellation of
            // the initiating run; after actual owner cancellation propagate.
            if (currentCoroutineContext().isActive && run.searchPermit.revoked &&
                run.request.dispatchPermit?.revoked != true
            ) {
                requireRunDispatch(run)
                return deniedSearchOutcome()
            }
            throw ce
        } catch (e: SearchException) {
            val latencyMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            val status = if (e.kind == SearchErrorKind.TIMEOUT) {
                SearchPrompt.Status.TIMEOUT
            } else {
                SearchPrompt.Status.ERROR
            }
            val message = when (e.kind) {
                SearchErrorKind.LOCAL_COMPATIBILITY -> {
                    warnSearch(run, R.string.chat_search_local_incompatible, openSettings = true)
                    "The local search component could not run. Do not retry this search or claim it provided evidence."
                }
                SearchErrorKind.UNAUTHORIZED -> {
                    if (settings.adapter.fixedAnonymous || bing) {
                        warnSearch(run, R.string.chat_free_denied, openSettings = true)
                        "The public source declined this request. No key was used."
                    } else {
                        warnSearch(run, R.string.chat_search_auth_failed, openSettings = true)
                        "Web search authentication failed."
                    }
                }
                SearchErrorKind.INSUFFICIENT_BALANCE -> {
                    warnSearch(run, R.string.chat_search_insufficient_balance, openSettings = true)
                    "The web search quota is exhausted."
                }
                SearchErrorKind.RATE_LIMITED -> {
                    warnSearch(run, R.string.chat_search_rate_limited, openSettings = false)
                    "Web search rate limit reached. Try again later."
                }
                SearchErrorKind.NOT_CONFIGURED, SearchErrorKind.INVALID_ENDPOINT -> {
                    warnSearch(run, R.string.chat_search_not_configured, openSettings = true)
                    "Web search is not configured."
                }
                SearchErrorKind.NETWORK -> {
                    warnSearch(run, R.string.chat_search_network, openSettings = false)
                    "Could not reach the search service."
                }
                SearchErrorKind.BAD_RESPONSE -> {
                    warnSearch(run, R.string.chat_search_response, openSettings = false)
                    "The search service returned an invalid response."
                }
                SearchErrorKind.RESPONSE_TOO_LARGE -> {
                    warnSearch(run, R.string.chat_search_oversize, openSettings = false)
                    "The response exceeded the size limit. Request fewer results without body text."
                }
                SearchErrorKind.TIMEOUT -> {
                    warnSearch(run, R.string.chat_search_timeout, openSettings = false)
                    "The search request timed out."
                }
            }
            WebOutcome(
                content = SearchPrompt.toolFailure(
                    query = query,
                    source = source,
                    latencyMs = latencyMs,
                    status = status,
                    reason = e.kind.name.lowercase(Locale.ROOT),
                    message = if (e.channels.isEmpty()) message else
                        "Incomplete search. " + e.channels.joinToString(" ") { it.wire() } + ". " + message,
                ),
                results = emptyList(),
            )
        } catch (_: Exception) {
            val latencyMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            warnSearch(run, R.string.chat_search_failed, openSettings = false)
            WebOutcome(
                content = SearchPrompt.toolFailure(
                    query = query,
                    source = source,
                    latencyMs = latencyMs,
                    status = SearchPrompt.Status.ERROR,
                    message = "Web search failed.",
                ),
                results = emptyList(),
            )
        }
    }

    private fun addUsage(current: TokenUsage?, delta: TokenUsage): TokenUsage {
        if (current == null) return delta
        fun sum(a: Int?, b: Int?): Int? =
            if (a == null && b == null) null else (a ?: 0) + (b ?: 0)
        return TokenUsage(
            promptTokens = sum(current.promptTokens, delta.promptTokens),
            completionTokens = sum(current.completionTokens, delta.completionTokens),
            totalTokens = sum(current.totalTokens, delta.totalTokens),
            reasoningTokens = sum(current.reasoningTokens, delta.reasoningTokens),
        )
    }

    private suspend fun warnSearch(
        run: StreamingRun,
        @StringRes message: Int,
        openSettings: Boolean,
        kind: NoticeKind = NoticeKind.ERROR,
    ) {
        val notice = ChatNotice(
            kind = kind,
            message = str(message),
            action = if (openSettings) NoticeAction.OPEN_SEARCH_SETTINGS else null,
        )
        run.searchWarning = notice
        run.searchWarningDismissed = false
        stateMutex.withLock {
            if (visibleTarget() != run.identity.target) return@withLock
            baseState = baseState.copy(notice = notice)
            publish()
        }
    }

    /** Body mutations mark both work lanes. Metadata-only events mark only
     * presentation; neither needs to construct the complete text per delta. */
    private fun scheduleTicker(run: StreamingRun) {
        run.work.markBodyChanged(run.identity.target is ChatTarget.Persisted)
        wakeStreamTicker(run)
    }

    private fun schedulePresentationTicker(run: StreamingRun) {
        run.work.markPresentationChanged()
        wakeStreamTicker(run)
    }

    private fun currentStreamingOwner(run: StreamingRun): Boolean {
        if (run.stopRequested || run.job?.isCancelled == true) return false
        return if (run.managedOrdinary) ordinaryBindings[run.identity]?.run === run
        else activeRun === run && (run.identity.target !is ChatTarget.Temporary ||
            temporaryTarget == run.identity.target)
    }

    /** onStop requests a best-effort immediate checkpoint of each admitted
     * ordinary owner, independent of whether its screen is displayed. This
     * does not start a request, expose temporary data or await disk I/O. */
    private fun requestOrdinaryCheckpointOnStop() {
        ordinaryBindings.values.forEach { binding ->
            val run = binding.run ?: return@forEach
            if (binding.collecting && run.identity.target is ChatTarget.Persisted && currentStreamingOwner(run)) {
                run.work.requestCheckpointNow()
                wakeStreamTicker(run)
            }
        }
    }

    private fun wakeStreamTicker(run: StreamingRun) {
        if (run.ticker?.isActive == true || !currentStreamingOwner(run)) return
        run.ticker = restoreWork.launch {
            while (isActive && currentStreamingOwner(run)) {
                val now = android.os.SystemClock.elapsedRealtime()
                val decision = run.work.next(
                    nowMs = now,
                    visible = screenForeground && visibleRun() === run,
                    writerActive = run.persister?.isActive == true,
                    characters = run.content.length.toLong() + run.reasoning.length.toLong(),
                )
                // Due persistence and presentation are independent, including
                // while the stream never stops producing text. Capturing a
                // checkpoint before publication also permits sharing the
                // same immutable body strings when both are due.
                if (decision.checkpoint) {
                    run.work.beginCheckpoint(now)?.let { ensurePersister(run, it) }
                }
                if (decision.publish) {
                    run.work.published(now)
                    publish()
                }
                if (decision.publish || decision.checkpoint) continue
                val wait = decision.delayMs ?: break
                delay(wait.coerceAtLeast(1L))
            }
        }
    }

    /** At most one actual writer in flight. Capture its exact immutable
     * revision on main before starting IO; subsequent deltas are coalesced,
     * never enqueue a series of outdated full rows. */
    private fun ensurePersister(run: StreamingRun, revision: Long) {
        if (run.identity.target !is ChatTarget.Persisted || !currentStreamingOwner(run)) {
            run.work.close()
            return
        }
        if (run.persister?.isActive == true) {
            run.work.checkpointCompleted(revision, success = false)
            return
        }
        val reasoning = run.reasoning.toString()
        val snapshot = run.baseMessage.copy(
            content = run.content.toString(),
            reasoningContent = reasoning.takeIf { it.isNotEmpty() },
            status = MessageStatus.STREAMING,
            updatedAt = System.currentTimeMillis(),
        )
        run.persister = restoreWork.launch {
            var saved = false
            try {
                if (currentStreamingOwner(run)) {
                    saved = io { conversationRepo.updateMessage(snapshot) }.isSuccess
                }
            } finally {
                run.work.checkpointCompleted(revision, saved)
                if (currentStreamingOwner(run)) wakeStreamTicker(run)
            }
        }
        if (run.persister == null) run.work.checkpointCompleted(revision, success = false)
    }

    private suspend fun finishRun(run: StreamingRun, cancelled: Boolean) {
        run.memoryToolSession?.revoke()
        // Never schedule another partial writer once terminal cleanup starts.
        // Wait for the already launched writer before persisting exact final text.
        run.work.close()
        run.ticker?.cancelAndJoin()
        run.persister?.cancelAndJoin()
        val tempOwner = run.identity.target as? ChatTarget.Temporary
        if (tempOwner != null && temporaryTarget != tempOwner) return

        val rawContent = run.content.toString()
        val reasoning = run.reasoning.toString()
        val hasOutput = rawContent.isNotEmpty() || reasoning.isNotEmpty()
        val error = run.error
        val errorKind = error?.kind
        // For a managed ordinary binding only a real user Stop/Delete is
        // cancelled. A lifecycle/owner cancellation has a typed interrupted
        // error, and a control-plane stopRequested is not user intent.
        val stopped = if (run.managedOrdinary) cancelled else cancelled || run.stopRequested

        val terminal = StreamTerminalPolicy.evaluate(
            stopped, error, hasOutput, rawContent.isNotBlank(), run.finishReason, run.terminalObserved,
        )
        val blockedLink = run.blockedLinkNotice?.takeIf {
            !stopped && error?.kind == ChatErrorKind.INVALID_REQUEST && error.detail == it.message
        }
        val errorText: String? = when {
            stopped -> null
            blockedLink != null -> blockedLink.message
            run.toolMarkupWithoutAnswer -> str(R.string.chat_tool_text_without_answer)
            error != null -> ChatErrorResources.describe(app, error.kind, error.detail)
            else -> when (terminal.issue) {
                StreamTerminalIssue.OUTPUT_LIMIT -> str(R.string.chat_stream_output_limit)
                StreamTerminalIssue.CONTENT_FILTERED -> str(R.string.chat_stream_content_filtered)
                StreamTerminalIssue.INCOMPLETE -> str(R.string.chat_stream_incomplete)
                StreamTerminalIssue.NO_ANSWER -> str(R.string.chat_stream_no_answer)
                null -> null
            }
        }
        val status = terminal.status
        val content = if (status == MessageStatus.COMPLETED &&
            rawContent.isNotBlank() &&
            run.searchResults.isNotEmpty()
        ) {
            SearchSources.withEvidenceAppendix(rawContent, run.searchResults, run.citationRegistry,
                SearchSources.Report(run.searchCandidates.takeUnless { run.searchCountUnknown },
                    run.searchResults.count { it.bodyExcerpt != null }, run.searchElapsedMs))
        } else {
            SearchSources.asAnswerText(rawContent)
        }
        val now = System.currentTimeMillis()
        val updated = run.baseMessage.copy(
            content = content,
            reasoningContent = if (reasoning.isNotEmpty()) reasoning else null,
            status = status,
            usage = usageWithMetrics(run, run.usage),
            finishReason = run.finishReason,
            errorInfo = errorText,
            updatedAt = now,
        )

        if (tempOwner != null) {
            stateMutex.withLock {
                if (temporaryTarget != tempOwner) return@withLock
                val saved = sessionStorage.finish(run.identity, updated)
                if (!saved) temporarySession.release(run.identity)
                if (syncTemporaryTree(tempOwner)) {
                    val notice = when {
                        blockedLink != null -> blockedLink
                        errorText != null -> ChatNotice(
                            NoticeKind.ERROR, errorText,
                            action = if (errorKind == ChatErrorKind.AUTH || errorKind == ChatErrorKind.FORBIDDEN) {
                                NoticeAction.OPEN_SETTINGS
                            } else null,
                        )
                        !saved -> ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save))
                        else -> if (!run.searchWarningDismissed) run.searchWarning else null
                    }
                    baseState = baseState.copy(notice = notice)
                    publish()
                }
            }
            // Strictly no ordinary node, active leaf, usage, history or preference writes.
            return
        }

        val saved = io { conversationRepo.finishOrdinaryTurn(updated) }.getOrDefault(false)
        if (!saved) rememberUnsettledTerminal(updated, run.job)
        val fresh = io { conversationRepo.getConversation(run.conversationId) }.getOrNull()

        val notice: ChatNotice? = when {
            blockedLink != null -> blockedLink
            errorText != null -> ChatNotice(
                kind = NoticeKind.ERROR,
                message = errorText,
                action = if (errorKind == ChatErrorKind.AUTH || errorKind == ChatErrorKind.FORBIDDEN) {
                    NoticeAction.OPEN_SETTINGS
                } else {
                    null
                },
            )
            !saved -> ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save))
            else -> if (!run.searchWarningDismissed) run.searchWarning else null
        }

        stateMutex.withLock {
            val base = baseState
            val onRunConversation = visibleTarget() == run.identity.target
            val allMessages = if (onRunConversation) replaceMessage(base.allMessages, updated) else base.allMessages

            val fallbackRow = (base.conversations.firstOrNull { it.id == run.conversationId }
                ?: base.conversation?.takeIf { it.id == run.conversationId })?.let { existing ->
                existing.copy(updatedAt = if (saved) maxOf(existing.updatedAt, now) else existing.updatedAt)
            }
            val row = fresh ?: fallbackRow
            val conversations = if (row != null) {
                upsertConversation(base.conversations, row)
            } else {
                base.conversations
            }

            val conversation = when {
                !onRunConversation -> base.conversation
                fresh != null -> fresh
                else -> base.conversation?.let { current ->
                    current.copy(updatedAt = if (saved) maxOf(current.updatedAt, now) else current.updatedAt)
                }
            }
            if (onRunConversation && conversation != null) {
                prefs.lastConversationId = conversation.id
            }
            baseState = base.copy(
                conversation = conversation,
                allMessages = allMessages,
                conversations = conversations,
                notice = if (onRunConversation) notice else base.notice,
            )
            publish()
        }
        if (generationJob === run.job) generationJob = null
    }

    /** Builds the request after the user message node. Returns null after showing a notice. */
    private suspend fun requestSelection(
        base: ChatUiState, captured: CapturedOrdinaryRun? = null, firstDraft: CapturedFirstDraft? = null,
    ): SelectedModel? {
        val profileId = captured?.profileId ?: firstDraft?.profileId ?: base.selectedProfileId
        val modelId = captured?.model?.modelId ?: firstDraft?.model?.modelId ?: base.selectedModelId
        if (profileId == null || modelId == null) {
            baseState = baseState.copy(
                notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_configure_model), NoticeAction.OPEN_SETTINGS),
            )
            publish()
            return null
        }
        val model = captured?.model ?: firstDraft?.model ?: base.modelsByProfile[profileId].orEmpty().firstOrNull { it.modelId == modelId }
        if (model == null) {
            baseState = baseState.copy(
                notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_model_unavailable), NoticeAction.OPEN_SETTINGS),
            )
            publish()
            return null
        }
        val profileResult = io { profileRepo.getProfileForNetwork(profileId) }
        val profile = profileResult.getOrNull()
        if (profile == null) {
            val keyUnreadable = profileResult.exceptionOrNull().hasSecretCipherCause()
            baseState = baseState.copy(
                notice = if (keyUnreadable) {
                    ChatNotice(
                        NoticeKind.ERROR,
                        str(R.string.settings_error_key_unreadable),
                        NoticeAction.OPEN_SETTINGS,
                    )
                } else {
                    ChatNotice(
                        NoticeKind.ERROR,
                        str(R.string.chat_model_unavailable),
                        NoticeAction.OPEN_SETTINGS,
                    )
                },
            )
            publish()
            return null
        }
        return SelectedModel(
            profileId, modelId, profile, RequestBudgetPolicy.limits(profile.protocol, model),
            model.capabilities(),
        )
    }

    /** Invalid known caps are admission errors, before committing a new draft/edit. */
    private fun requestBudget(
        base: ChatUiState,
        selected: SelectedModel,
        generation: GenerationParams,
    ): BudgetPlan.Ready? = when (val plan = RequestBudgetPolicy.plan(
        selected.budgetLimits, generation.contextLimit, generation.maxOutputTokens,
    )) {
        is BudgetPlan.Ready -> plan
        is BudgetPlan.Rejected -> {
            baseState = base.copy(notice = ChatNotice(
                NoticeKind.ERROR,
                ChatErrorResources.describe(app, ChatErrorKind.CONTEXT_LENGTH, plan.detail),
            ))
            publish()
            null
        }
    }

    private fun selectedModel(state: ChatUiState): ModelInfo? {
        val profileId = state.selectedProfileId ?: return null
        val modelId = state.selectedModelId ?: return null
        return state.modelsByProfile[profileId]?.firstOrNull { it.modelId == modelId }
    }

    /**
     * Blocks a send/regenerate/edit when the target model explicitly lacks
     * vision support and [hasImages] is true. Keeps pending images and history
     * intact; shows the image-support notice instead of silently dropping them.
     */
    private fun blockUnsupportedImages(
        base: ChatUiState,
        selected: SelectedModel,
        hasImages: Boolean,
    ): Boolean {
        if (!ModelCapabilityGate.blocksImageInput(selected.capabilities, hasImages)) return false
        baseState = base.copy(
            notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_model_no_image_support)),
        )
        publish()
        return true
    }

    private fun Throwable?.hasSecretCipherCause(): Boolean {
        var current = this
        val seen = HashSet<Throwable>()
        while (current != null && seen.add(current)) {
            if (current is SecretCipherException) return true
            current = current.cause
        }
        return false
    }

    /**
     * All three temporary commands use the tested RAM workflow. No ordinary
     * conversation read, attachment-row lookup, draft write or DB leaf update.
     * Unlike the persisted admission, this preparation does not use NonCancellable.
     */
    private suspend fun prepareTemporary(
        owner: ChatTarget.Temporary,
        command: TemporaryCommand,
    ): StreamingRun? = stateMutex.withLock {
        // This command was admitted on the visible screen already. Only its
        // RAM owner's actual foreground gate decides continuation during a
        // retained configuration change; true background revokes preparation.
        if (temporaryTarget != owner || !temporarySession.canPrepare(owner)) return@withLock null
        val base = baseState
        val selected = requestSelection(base) ?: return@withLock null
        if (temporaryTarget != owner || !currentCoroutineContext().isActive ||
            !temporarySession.canPrepare(owner)) return@withLock null
        val generation = base.generationParams
        val budgetPlan = requestBudget(base, selected, generation) ?: return@withLock null
        val result = temporaryWorkflow.prepare(
            owner, command, selected.profileId, selected.modelId, budgetPlan.inputLimit,
            generation.maxMessages, System.currentTimeMillis(),
        )
        if (!syncTemporaryTree(owner)) return@withLock null
        publishDraft()
        when (result) {
            is TemporaryPreparation.Refused -> {
                val resource = when (result.reason) {
                    TemporaryRefusal.CLOSED_OR_BUSY -> R.string.chat_error_not_available
                    TemporaryRefusal.STALE_DRAFT -> R.string.chat_error_not_available
                    TemporaryRefusal.ATTACHMENTS_UNSUPPORTED -> R.string.chat_attachment_unsupported
                    TemporaryRefusal.EMPTY_MESSAGE -> R.string.chat_message_empty
                    TemporaryRefusal.SOURCE_NOT_AVAILABLE -> R.string.chat_error_not_available
                    TemporaryRefusal.INVALID_BUDGET -> R.string.chat_error_empty_context
                    TemporaryRefusal.EMPTY_CONTEXT -> R.string.chat_error_empty_context
                    TemporaryRefusal.SAVE_FAILED -> R.string.chat_error_save
                }
                baseState = baseState.copy(notice = ChatNotice(NoticeKind.ERROR, str(resource)))
                publish()
                null
            }
            is TemporaryPreparation.Ready -> {
                baseState = baseState.copy(notice = null)
                val context = result.context
                registerRun(
                    conversationId = owner.id,
                    placeholder = result.placeholder,
                    profile = selected.profile,
                    modelId = selected.modelId,
                    contextMessages = context.messages,
                    contextDroppedCount = context.droppedCount,
                    contextEstimatedTokens = context.estimatedTokens,
                    contextRemainingTokens = context.remainingTokens,
                    droppedSummary = context.droppedSummary,
                    searchMode = base.searchMode,
                    thinkingLevel = base.thinkingLevel,
                    budgetPlan = budgetPlan,
                    generationParams = generation,
                    identity = result.identity,
                    dispatchPermit = result.permit,
                )
            }
        }
    }

    private fun visibleUnconfirmedTurn(): UnconfirmedTurn? {
        return when (val target = visibleTarget()) {
            is ChatTarget.Persisted -> unconfirmedTurns[target.id]
            is ChatTarget.Temporary -> null
            null -> unconfirmedTurns.values.firstOrNull {
                it.plan.createsConversation && it.attemptedDraft?.token == draftSession.current.token
            }
        }
    }

    /** One explicit new tap may resolve the old save, never replay its HTTP call. */
    private fun requestUnconfirmedReadback(): Boolean {
        val pending = visibleUnconfirmedTurn() ?: return false
        restoreWork.launch { resolveUnconfirmedTurn(pending) }
        return true
    }

    private suspend fun resolveUnconfirmedTurn(pending: UnconfirmedTurn) = stateMutex.withLock {
        if (unconfirmedTurns[pending.plan.conversation.id] !== pending || temporaryTarget != null) return@withLock
        withContext(NonCancellable) {
            val result = io { conversationRepo.resolveOrdinaryTurn(pending.plan) }.getOrDefault(OrdinaryTurnCommitResult.Indeterminate)
            when (result) {
                is OrdinaryTurnCommitResult.Committed -> {
                    if (receiptMatches(pending.plan, result.receipt)) {
                        finishRecoveredReceipt(pending, result.receipt)
                    } else showTurnSaveNotice(R.string.chat_run_commit_unknown)
                }
                is OrdinaryTurnCommitResult.Rejected -> {
                    unconfirmedTurns.remove(pending.plan.conversation.id)
                    showTurnSaveNotice(R.string.chat_run_commit_conflict)
                }
                OrdinaryTurnCommitResult.Indeterminate -> showTurnSaveNotice(R.string.chat_run_commit_unknown)
            }
        }
    }

    private fun receiptMatches(plan: OrdinaryTurnPlan, receipt: OrdinaryTurnReceipt): Boolean =
        receipt.attemptId == plan.attemptId && receipt.conversation.id == plan.conversation.id &&
            receipt.conversation.activeLeafId == plan.assistant.id && receipt.assistantMessageId == plan.assistant.id &&
            receipt.userMessageId == (plan.newUser?.id ?: plan.assistant.parentId) &&
            receipt.committedAttachmentIds == plan.attachments.map { it.id }

    private fun showTurnSaveNotice(@StringRes resource: Int) {
        baseState = baseState.copy(notice = ChatNotice(NoticeKind.ERROR, str(resource)))
        publish()
    }

    private suspend fun commitTurn(pending: UnconfirmedTurn): OrdinaryTurnReceipt? {
        val result = io { conversationRepo.commitOrdinaryTurn(pending.plan) }
            .getOrDefault(OrdinaryTurnCommitResult.Indeterminate)
        return when (result) {
            is OrdinaryTurnCommitResult.Committed -> {
                if (!receiptMatches(pending.plan, result.receipt)) {
                    unconfirmedTurns[pending.plan.conversation.id] = pending
                    if (!recoveryOwner.isActive) rememberUnsettledTerminal(pending.plan.assistant, recoveryOwner)
                    showTurnSaveNotice(R.string.chat_run_commit_unknown)
                    null
                } else if (!result.newlyCommitted) {
                    finishRecoveredReceipt(pending, result.receipt)
                    null
                } else result.receipt
            }
            is OrdinaryTurnCommitResult.Rejected -> {
                showTurnSaveNotice(if (result.reason == OrdinaryTurnCommitFailure.CONFLICT)
                    R.string.chat_run_commit_conflict else R.string.chat_error_save)
                null
            }
            OrdinaryTurnCommitResult.Indeterminate -> {
                unconfirmedTurns[pending.plan.conversation.id] = pending
                if (!recoveryOwner.isActive) rememberUnsettledTerminal(pending.plan.assistant, recoveryOwner)
                showTurnSaveNotice(R.string.chat_run_commit_unknown)
                null
            }
        }
    }

    private suspend fun storeNewConversationOptions(
        id: String, search: SearchMode, thinking: ThinkingLevel, generation: GenerationParams,
    ): GenerationWriteResult = io {
        withContext(Dispatchers.IO) {
            prefs.setSearchModeForConversation(id, search)
            prefs.setThinkingLevelForConversation(id, thinking)
            prefs.commitGenerationForConversation(id, generation)
        }
    }.getOrDefault(GenerationWriteResult.UNCONFIRMED)

    private suspend fun finishRecoveredReceipt(pending: UnconfirmedTurn, receipt: OrdinaryTurnReceipt) {
        // Keep an unresolved local guard until publishing this verified
        // receipt succeeds. Never turn a UI/prefs failure into a new send.
        unconfirmedTurns[pending.plan.conversation.id] = pending
        try {
            showRecoveredTurn(pending, receipt)
            if (unconfirmedTurns[pending.plan.conversation.id] === pending) {
                unconfirmedTurns.remove(pending.plan.conversation.id)
            }
        } catch (_: Exception) {
            showTurnSaveNotice(R.string.chat_run_saved_recover)
        }
    }

    /** A real recovered receipt is visible and manually retryable, but never sends automatically. */
    private suspend fun showRecoveredTurn(pending: UnconfirmedTurn, receipt: OrdinaryTurnReceipt) {
        val plan = pending.plan
        val originStillVisible = visibleTarget() == pending.origin &&
            (pending.attemptedDraft == null || draftSession.isCurrent(pending.attemptedDraft.token))
        // Durable receipt is verified before any best-effort terminal/UI I/O.
        // Consume only that actual draft and transfer only its committed files.
        if (originStillVisible && pending.attemptedDraft != null) {
            draftSession.acceptPersisted(pending.attemptedDraft)
            publishDraft()
        }
        val committed = receipt.committedAttachmentIds.toHashSet()
        baseState = baseState.copy(pendingAttachments = baseState.pendingAttachments.filterNot { it.id in committed })
        val terminal = plan.assistant.copy(
            status = MessageStatus.INTERRUPTED,
            errorInfo = str(R.string.chat_run_saved_recover),
            updatedAt = System.currentTimeMillis(),
        )
        // Only the actual still-PENDING assistant of this exact receipt may be
        // interrupted; a later terminal or in-flight result is never overwritten.
        val terminalSaved = io { conversationRepo.finishOrdinaryTurn(terminal, onlyPending = true) }.getOrDefault(false)
        if (!terminalSaved && !recoveryOwner.isActive) rememberUnsettledTerminal(terminal, recoveryOwner)
        val fresh = io { conversationRepo.getConversation(receipt.conversation.id) }.getOrNull() ?: receipt.conversation
        val rows = io { conversationRepo.messages(fresh.id) }.getOrNull()
        val optionsSaved = !plan.createsConversation ||
            storeNewConversationOptions(fresh.id, pending.searchMode, pending.thinkingLevel, pending.generation) == GenerationWriteResult.SAVED
        val base = baseState
        val remaining = base.pendingAttachments
        val showCommittedConversation = originStillVisible || visibleTarget() == ChatTarget.Persisted(fresh.id)
        val knownRows = if (base.conversation?.id == fresh.id) base.allMessages else emptyList()
        val withKnownUser = plan.newUser?.let { replaceMessage(knownRows, it) } ?: knownRows
        val updatedRows = rows ?: replaceMessage(withKnownUser, if (terminalSaved) terminal else plan.assistant)
        if (showCommittedConversation) {
            prefs.lastConversationId = fresh.id
            baseState = base.copy(
                conversation = fresh, allMessages = updatedRows,
                conversations = upsertConversation(base.conversations, fresh),
                pendingAttachments = remaining,
                searchMode = if (plan.createsConversation) pending.searchMode else base.searchMode,
                thinkingLevel = if (plan.createsConversation) pending.thinkingLevel else base.thinkingLevel,
                generationParams = if (plan.createsConversation) {
                    if (optionsSaved) pending.generation else prefs.generationForConversation(fresh.id)
                } else base.generationParams,
                notice = if (optionsSaved) ChatNotice(NoticeKind.INFO, str(R.string.chat_run_saved_recover))
                    else ChatNotice(NoticeKind.ERROR, str(R.string.chat_generation_birth_save_failed)),
            )
            refreshAttachmentMetrics(fresh.id)
        } else {
            baseState = base.copy(conversations = upsertConversation(base.conversations, fresh), pendingAttachments = remaining)
        }
        publish()
    }

    private suspend fun prepareSendLocked(
        attempted: ComposerDraft,
        pendingIds: List<String>,
        captured: CapturedOrdinaryRun? = null,
        binding: OrdinaryBinding? = null,
        birth: FirstDraftBinding? = null,
    ): StreamingRun? {
        // Work queued behind navigation/import must never send into a different draft.
        if (temporaryTarget != null || !draftSession.isCurrent(attempted.token)) return null
        val first = birth?.admission?.snapshot()
        if ((birth != null && (first == null || birth.cancelled || captured != null || binding != null)) ||
            (birth == null && (captured == null || binding == null))) return null
        val base = baseState
        val clean = attempted.text.trim()
        val pending = captured?.pendingAttachments ?: first?.pendingAttachments ?: return null
        if (base.pendingAttachments != pending || pending.map { it.id } != pendingIds) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.INFO, str(R.string.chat_attachment_draft_changed)))
            publish()
            return null
        }
        if (!ChatComposerRules.canSend(clean, pending.size)) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_message_empty)))
            publish()
            return null
        }
        val selected = requestSelection(base, captured, first) ?: return null
        val existing = captured?.conversation ?: base.conversation
        if (first != null && existing != null) return null
        val activePath = captured?.parentPath ?: if (existing == null) {
            emptyList()
        } else {
            ConversationTree.activePath(base.allMessages, existing.activeLeafId)
        }
        val hasImages = pending.any { it.documentKind == null } || pathHasImages(activePath)
        if (blockUnsupportedImages(base, selected, hasImages)) return null
        val now = System.currentTimeMillis()
        val generation = captured?.generation ?: first?.generation ?: return null
        val budgetPlan = requestBudget(base, selected, generation) ?: return null
        val maxInputTokens = budgetPlan.inputLimit
        val searchMode = captured?.searchMode ?: first?.searchMode ?: return null
        val thinkingLevel = captured?.thinkingLevel ?: first?.thinkingLevel ?: return null
        if (binding?.gate?.permit?.revoked == true || birth?.cancelled == true) return null
        val conversation = existing ?: Conversation(
            id = first?.attempt?.candidateConversationId ?: return null,
            title = TitleGenerator.fromFirstMessage(clean, defaultConversationTitle()),
            createdAt = now, updatedAt = now,
            profileId = selected.profileId, modelId = selected.modelId,
        )
        val all = captured?.nodes ?: if (existing == null) emptyList() else base.allMessages
        val parentId = captured?.parentId
        val user = userNode(conversation.id, parentId, clean, now, pending.map { it.id },
            id = first?.attempt?.userMessageId ?: UUID.randomUUID().toString())
        val attachmentRows = pending.map { it.toAttachment(conversation.id, user.id, now) }
        val withUser = all + user
        // The private pending files already exist; fit against staged row
        // metadata before committing anything. No DB attachment transfer yet.
        if (pending.isNotEmpty() && io { withContext(Dispatchers.IO) {
                pending.all { item -> File(item.localPath).let { it.isFile && it.canRead() } }
            } }.getOrDefault(false) == false
        ) {
            showTurnSaveNotice(R.string.chat_attachment_corrupt)
            return null
        }
        val context = buildImageContext(
            ConversationTree.activePath(withUser, user.id),
            maxInputTokens = maxInputTokens, maxMessages = generation.maxMessages,
            extraAttachments = if (attachmentRows.isEmpty()) emptyMap() else mapOf(user.id to attachmentRows),
        )
        if (!OrdinaryInputGate.hasActualNewestUser(context, user.id)) {
            // An estimated image/document count can retain a blank USER even
            // when attachment bytes/text did not materialize. Keep the actual
            // draft and files rather than committing or sending empty input.
            showTurnSaveNotice(R.string.chat_error_empty_context)
            return null
        }
        if (binding?.gate?.permit?.revoked == true || birth?.cancelled == true) return null
        val assistant = assistantNode(
            conversationId = conversation.id, parentId = user.id,
            profileId = selected.profileId, modelId = selected.modelId,
            createdAt = nextCreatedAt(withUser, now),
            id = binding?.identity?.runId ?: first?.attempt?.assistantMessageId ?: return null,
            initialStatus = MessageStatus.PENDING,
        )
        val plan = OrdinaryTurnPlan(
            attemptId = first?.attempt?.attemptId ?: assistant.id, operation = OrdinaryTurnOperation.SEND,
            conversation = conversation, createsConversation = existing == null,
            newUser = user, assistant = assistant, attachments = attachmentRows, now = now,
        )
        val receipt = commitTurn(UnconfirmedTurn(plan, attempted, visibleTarget(), searchMode, thinkingLevel, generation))
            ?: return null
        binding?.committedPlaceholder = assistant
        birth?.committedPlaceholder = assistant
        // A birth may become an ordinary persisted binding only from this
        // exact real commit receipt. A cancellation during SQLite commit
        // preserves the saved turn but never grants dispatch.
        val identity = RunIdentity(ChatTarget.Persisted(receipt.conversation.id), assistant.id)
        val draftAccepted = if (birth != null) {
            val birthReceipt = FirstDraftCommitReceipt(
                receipt.attemptId, identity, receipt.userMessageId, receipt.assistantMessageId,
            )
            birth.admission?.acceptCommittedDraft(
                birthReceipt, receipt.committedAttachmentIds, visibleTarget(), draftSession,
            ) == true
        } else binding?.admission?.acceptCommittedDraft(identity, visibleTarget(), true, draftSession) == true
        publishDraft()
        val shown = receipt.conversation
        val optionsSaved = existing != null ||
            storeNewConversationOptions(shown.id, searchMode, thinkingLevel, generation) == GenerationWriteResult.SAVED
        if (!optionsSaved) birth?.generationSaveFailed = true
        if (birth != null) {
            // A draft's RAM opt-in never grants access to a provisional ID.
            // Transfer only after the exact genuine receipt consumed this
            // draft, saved the options and still owns the reservation.
            val draftIntent = birth.memoryToolIntent
            birth.memoryToolIntent = if (draftAccepted && optionsSaved && !birth.cancelled) {
                io {
                    withContext(Dispatchers.IO) {
                        container.memoryPrivacy.adoptDraftTools(
                            draftIntent, attempted.token, shown.id, searchMode,
                        )
                    }
                }.getOrNull()
            } else {
                container.memoryPrivacy.clearDraftTools(attempted.token)
                null
            }
        }
        val remaining = baseState.pendingAttachments.filterNot { it.id in receipt.committedAttachmentIds }
        // If the original scope vanished, never navigate or send on its behalf.
        if (!draftAccepted) {
            baseState = baseState.copy(
                conversations = upsertConversation(baseState.conversations, shown),
                pendingAttachments = remaining,
                notice = if (optionsSaved) ChatNotice(NoticeKind.INFO, str(R.string.chat_run_saved_recover))
                    else ChatNotice(NoticeKind.ERROR, str(R.string.chat_generation_birth_save_failed)),
            )
            publish()
            return null
        }
        prefs.lastConversationId = shown.id
        baseState = baseState.copy(
            conversation = shown, allMessages = withUser + assistant,
            conversations = upsertConversation(baseState.conversations, shown),
            searchMode = if (captured != null) baseState.searchMode else searchMode,
            thinkingLevel = if (captured != null) baseState.thinkingLevel else thinkingLevel,
            generationParams = if (captured != null) baseState.generationParams
                else if (optionsSaved) generation else prefs.generationForConversation(shown.id),
            notice = if (optionsSaved) null else ChatNotice(NoticeKind.ERROR, str(R.string.chat_generation_birth_save_failed)),
            pendingAttachments = remaining,
        )
        // The actual message/attachment receipt is preserved, but an
        // unconfirmed first-conversation setting must not create a runnable
        // binding or cause any model HTTP. The existing exact finalizer marks
        // the saved placeholder interrupted and releases its reservation.
        if (!optionsSaved) {
            publish()
            return null
        }
        val ordinary = if (birth != null) {
            if (firstDraftBinding !== birth || birth.cancelled) {
                publish()
                return null
            }
            val actual = FirstDraftCommitReceipt(receipt.attemptId, identity, receipt.userMessageId, receipt.assistantMessageId)
            val bound = ordinaryRegistry.bindFirstDraft(birth.reservation, actual)
            if (bound == null || bound is RunAdmission.Rejected) {
                publish()
                return null
            }
            val real = OrdinaryBinding(identity, null, birth.latencyTrace)
            real.searchPermit = birth.searchPermit
            real.memoryToolIntent = birth.memoryToolIntent
            birth.memoryToolIntent = null
            real.job = birth.job
            real.committedPlaceholder = assistant
            real.gate.permit.setForegroundBeforeFirstDispatch(screenForeground)
            ordinaryBindings[identity] = real
            birth.ordinary = real
            if (bound is RunAdmission.Started) dispatchOrdinaryTickets(listOf(bound.work))
            // Switch to the real scoped Stop target before metrics I/O can
            // yield; the old birth ID must never stop this bound run.
            publish()
            real
        } else binding ?: return null
        refreshAttachmentMetrics(shown.id)
        return registerRun(
            conversationId = conversation.id, placeholder = assistant,
            profile = selected.profile, modelId = selected.modelId,
            contextMessages = context.messages, contextDroppedCount = context.droppedCount,
            contextEstimatedTokens = context.estimatedTokens, contextRemainingTokens = context.remainingTokens,
            droppedSummary = context.droppedSummary, searchMode = searchMode, thinkingLevel = thinkingLevel,
            budgetPlan = budgetPlan, generationParams = generation,
            identity = identity, dispatchPermit = ordinary.gate.permit, ordinaryOwner = ordinary,
            memoryDraftToken = attempted.token,
            memoryToolsSupported = selected.capabilities.tools,
            freshProposalUser = user,
        )
    }

    private suspend fun prepareRegenerateLocked(
        messageId: String,
        captured: CapturedOrdinaryRun? = null,
        binding: OrdinaryBinding? = null,
    ): StreamingRun? {
        if (temporaryTarget != null) return null
        val base = baseState
        val existing = captured?.conversation ?: base.conversation
        if (existing == null) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_not_available)))
            publish()
            return null
        }
        val nodes = captured?.nodes ?: base.allMessages
        val source = captured?.source ?: nodes.firstOrNull { it.id == messageId }
        if (source == null || source.role != Role.ASSISTANT) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_not_available)))
            publish()
            return null
        }
        val selected = requestSelection(base, captured) ?: return null
        val parentId = if (captured != null) captured.parentId else source.parentId
        val pathToParent = captured?.parentPath ?: if (parentId == null) {
            emptyList()
        } else {
            ConversationTree.activePath(nodes, parentId)
        }
        if (blockUnsupportedImages(base, selected, pathHasImages(pathToParent))) {
            return null
        }
        val generation = captured?.generation ?: prefs.generationForConversation(existing.id)
        val budgetPlan = requestBudget(base, selected, generation) ?: return null
        val maxInputTokens = budgetPlan.inputLimit
        val searchMode = captured?.searchMode ?: prefs.searchModeForConversation(existing.id)
        val thinkingLevel = captured?.thinkingLevel ?: prefs.thinkingLevelForConversation(existing.id)
        val now = System.currentTimeMillis()
        val placeholder = assistantNode(
            conversationId = existing.id,
            parentId = parentId,
            profileId = selected.profileId,
            modelId = selected.modelId,
            createdAt = nextCreatedAt(nodes, now),
            id = binding?.identity?.runId ?: UUID.randomUUID().toString(),
            initialStatus = MessageStatus.PENDING,
        )
        val context = buildImageContext(
            pathToParent + placeholder,
            maxInputTokens = maxInputTokens,
            maxMessages = generation.maxMessages,
        )
        if (context.messages.isEmpty()) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_empty_context)))
            publish()
            return null
        }
        if (binding?.gate?.permit?.revoked == true) return null
        val plan = OrdinaryTurnPlan(
            attemptId = placeholder.id, operation = OrdinaryTurnOperation.REGENERATE,
            conversation = existing, createsConversation = false, newUser = null,
            assistant = placeholder, attachments = emptyList(), now = now, source = source,
        )
        val receipt = commitTurn(UnconfirmedTurn(plan, null, visibleTarget(), searchMode, thinkingLevel, generation))
            ?: return null
        binding?.committedPlaceholder = placeholder
        val shown = receipt.conversation
        prefs.lastConversationId = shown.id
        baseState = baseState.copy(
            conversation = shown, allMessages = nodes + placeholder,
            conversations = upsertConversation(baseState.conversations, shown),
            searchMode = if (captured != null) baseState.searchMode else searchMode,
            thinkingLevel = if (captured != null) baseState.thinkingLevel else thinkingLevel,
            notice = null,
        )
        val run = registerRun(
            conversationId = existing.id,
            placeholder = placeholder,
            profile = selected.profile,
            modelId = selected.modelId,
            contextMessages = context.messages,
            contextDroppedCount = context.droppedCount,
            contextEstimatedTokens = context.estimatedTokens,
            contextRemainingTokens = context.remainingTokens,
            droppedSummary = context.droppedSummary,
            searchMode = searchMode,
            thinkingLevel = thinkingLevel,
            budgetPlan = budgetPlan,
            generationParams = generation,
            identity = binding?.identity ?: RunIdentity(ChatTarget.Persisted(existing.id), placeholder.id),
            dispatchPermit = binding?.gate?.permit,
            ordinaryOwner = binding,
            memoryToolsSupported = selected.capabilities.tools,
        )
        return run
    }

    /**
     * Edit user message: new sibling user node under the original parent, a new assistant
     * reply under it, and the active leaf moves to that reply. Nothing is overwritten.
     */
    private suspend fun prepareEditAndResendLocked(
        messageId: String,
        newText: String,
        captured: CapturedOrdinaryRun? = null,
        binding: OrdinaryBinding? = null,
    ): StreamingRun? {
        if (temporaryTarget != null) return null
        val base = baseState
        val existing = captured?.conversation ?: base.conversation
        if (existing == null) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_not_available)))
            publish()
            return null
        }
        val nodes = captured?.nodes ?: base.allMessages
        val source = captured?.source ?: nodes.firstOrNull { it.id == messageId }
        if (source == null || source.role != Role.USER) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_not_available)))
            publish()
            return null
        }
        val clean = newText.trim()
        if (clean.isEmpty()) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_message_empty)))
            publish()
            return null
        }
        val selected = requestSelection(base, captured) ?: return null
        val parentId = if (captured != null) captured.parentId else source.parentId
        val pathToParent = captured?.parentPath ?: if (parentId == null) {
            emptyList()
        } else {
            ConversationTree.activePath(nodes, parentId)
        }
        // Edited sibling keeps the source message's attachments: rows are
        // copied (new ids, same app-private file) so the original branch stays
        // intact. The shared file is removed with the conversation.
        val sourceRows = if (source.attachmentIds.isEmpty()) {
            emptyList()
        } else {
            val loaded = io { attachmentRepo.attachmentsForMessages(listOf(source.id)) }
            if (loaded.isFailure) {
                baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save)))
                publish()
                return null
            }
            val rows = loaded.getOrDefault(emptyList())
            if (captured != null && (rows.any {
                    it.conversationId != existing.id || it.messageId != source.id || it.id !in source.attachmentIds
                } || rows.map { it.id }.toSet() != source.attachmentIds.toSet())) {
                baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_save)))
                publish()
                return null
            }
            rows
        }
        val hasImages = sourceRows.any { DocumentKind.fromMimeType(it.mimeType) == null } ||
            pathHasImages(pathToParent)
        if (blockUnsupportedImages(base, selected, hasImages)) return null
        val generation = captured?.generation ?: prefs.generationForConversation(existing.id)
        val budgetPlan = requestBudget(base, selected, generation) ?: return null
        val maxInputTokens = budgetPlan.inputLimit
        val searchMode = captured?.searchMode ?: prefs.searchModeForConversation(existing.id)
        val thinkingLevel = captured?.thinkingLevel ?: prefs.thinkingLevelForConversation(existing.id)
        val now = System.currentTimeMillis()
        val copiedIds = sourceRows.map { UUID.randomUUID().toString() }
        val user = userNode(existing.id, parentId, clean, nextCreatedAt(nodes, now), copiedIds)
        val copiedRows = sourceRows.mapIndexed { index, row ->
            row.copy(id = copiedIds[index], conversationId = existing.id, messageId = user.id, createdAt = now)
        }
        val context = buildImageContext(
            pathToParent + user,
            extraAttachments = if (copiedRows.isEmpty()) emptyMap() else mapOf(user.id to copiedRows),
            maxInputTokens = maxInputTokens,
            maxMessages = generation.maxMessages,
        )
        if (!OrdinaryInputGate.hasActualNewestUser(context, user.id)) {
            baseState = base.copy(notice = ChatNotice(NoticeKind.ERROR, str(R.string.chat_error_empty_context)))
            publish()
            return null
        }
        if (binding?.gate?.permit?.revoked == true) return null
        val withUser = nodes + user
        val assistant = assistantNode(
            conversationId = existing.id,
            parentId = user.id,
            profileId = selected.profileId,
            modelId = selected.modelId,
            createdAt = nextCreatedAt(withUser, now),
            id = binding?.identity?.runId ?: UUID.randomUUID().toString(),
            initialStatus = MessageStatus.PENDING,
        )
        val plan = OrdinaryTurnPlan(
            attemptId = assistant.id, operation = OrdinaryTurnOperation.EDIT_AND_RESEND,
            conversation = existing, createsConversation = false, newUser = user,
            assistant = assistant, attachments = copiedRows, now = now,
            source = source, sourceAttachments = sourceRows,
        )
        val receipt = commitTurn(UnconfirmedTurn(plan, null, visibleTarget(), searchMode, thinkingLevel, generation))
            ?: return null
        binding?.committedPlaceholder = assistant
        val shown = receipt.conversation
        prefs.lastConversationId = shown.id
        baseState = baseState.copy(
            conversation = shown, allMessages = withUser + assistant,
            conversations = upsertConversation(baseState.conversations, shown),
            searchMode = if (captured != null) baseState.searchMode else searchMode,
            thinkingLevel = if (captured != null) baseState.thinkingLevel else thinkingLevel,
            notice = null,
        )
        refreshAttachmentMetrics(existing.id)
        val run = registerRun(
            conversationId = existing.id,
            placeholder = assistant,
            profile = selected.profile,
            modelId = selected.modelId,
            contextMessages = context.messages,
            contextDroppedCount = context.droppedCount,
            contextEstimatedTokens = context.estimatedTokens,
            contextRemainingTokens = context.remainingTokens,
            droppedSummary = context.droppedSummary,
            searchMode = searchMode,
            thinkingLevel = thinkingLevel,
            budgetPlan = budgetPlan,
            generationParams = generation,
            identity = binding?.identity ?: RunIdentity(ChatTarget.Persisted(existing.id), assistant.id),
            dispatchPermit = binding?.gate?.permit,
            ordinaryOwner = binding,
            memoryToolsSupported = selected.capabilities.tools,
            freshProposalUser = user,
        )
        return run
    }

    /** Registers [placeholder] as the active streaming message and publishes the first frame. */
    private fun registerRun(
        conversationId: String,
        placeholder: MessageNode,
        profile: ApiProfile,
        modelId: String,
        contextMessages: List<com.lightchat.app.network.WireMessage>,
        contextDroppedCount: Int,
        contextEstimatedTokens: Int,
        contextRemainingTokens: Int,
        droppedSummary: String?,
        searchMode: SearchMode,
        thinkingLevel: ThinkingLevel,
        budgetPlan: BudgetPlan.Ready,
        generationParams: GenerationParams,
        identity: RunIdentity = RunIdentity(ChatTarget.Persisted(conversationId), placeholder.id),
        dispatchPermit: DispatchPermit? = null,
        ordinaryOwner: OrdinaryBinding? = null,
        memoryDraftToken: String? = null,
        memoryToolsSupported: Boolean? = null,
        freshProposalUser: MessageNode? = null,
    ): StreamingRun {
        val now = System.currentTimeMillis()
        val trace = ordinaryOwner?.latencyTrace ?: temporaryLatencyTrace ?: RequestTrace()
        val memoryQuery = if (identity.target is ChatTarget.Persisted) {
            freshProposalUser?.takeIf {
                it.id == placeholder.parentId && it.conversationId == conversationId && it.role == Role.USER
            }?.content ?: baseState.allMessages.firstOrNull {
                it.id == placeholder.parentId && it.conversationId == conversationId && it.role == Role.USER
            }?.content
        } else null
        val run = StreamingRun(
            conversationId = conversationId,
            identity = identity,
            managedOrdinary = ordinaryOwner != null,
            baseMessage = placeholder,
            memoryQuery = memoryQuery,
            requestedPage = (memoryQuery ?: baseState.allMessages.firstOrNull {
                it.id == placeholder.parentId && it.conversationId == conversationId && it.role == Role.USER
            }?.content)?.takeIf(UserPage::looksLikeCommand),
            routeLabel = channelLabel(profile),
            routeFingerprint = if (identity.target is ChatTarget.Persisted) sessionFingerprint(conversationId) else null,
            request = scopedChatRequest(ChatRequest(
                profile = profile,
                modelId = modelId,
                messages = contextMessages,
                temperature = generationParams.temperature?.takeIf { it.isFinite() },
                topP = generationParams.topP?.takeIf { it.isFinite() && it in 0.0..1.0 },
                maxOutputTokens = budgetPlan.wireMaxOutputTokens,
                conversationId = conversationId,
                // Models that explicitly declare no reasoning support must not
                // receive a reasoning-effort parameter, even if a level is stored.
                thinkingLevel = if (
                    baseState.modelsByProfile[profile.id]
                        ?.firstOrNull { it.modelId == modelId }
                        ?.capabilities()?.reasoning == false
                ) {
                    ThinkingLevel.AUTO
                } else {
                    thinkingLevel
                },
                trackTimings = true,
                requestTrace = trace,
            ), identity.target, dispatchPermit).let { scoped ->
                if (ordinaryOwner != null) scoped.copy(dispatchPermit = ordinaryOwner.gate.permit)
                else scoped
            },
            job = ordinaryOwner?.job ?: generationJob,
            searchMode = searchMode,
            maxInputTokens = budgetPlan.inputLimit,
            outputLimitTokens = budgetPlan.reservedOutputTokens,
            automaticOutput = budgetPlan.automaticOutput,
            contextDroppedCount = contextDroppedCount,
            estimatedInputTokens = contextEstimatedTokens,
            contextRemainingTokens = contextRemainingTokens,
            droppedSummary = droppedSummary,
        )
        // Actual durable ordinary identity and selected provider snapshot, not
        // the displayed preflight model or a model-provided flag. Temporary
        // targets never obtain a read lease.
        run.memoryToolsSupported = memoryToolsSupported
        run.memoryLease = container.memoryPrivacy.beginRead(
            identity, MemoryRecipient.from(profile, modelId), memoryDraftToken, searchMode,
        )
        // Explicit tool intent is frozen when the user admitted this run;
        // later settings changes may only revoke it, never give it new authority.
        if (ordinaryOwner != null && ordinaryOwner.identity == identity &&
            identity.target is ChatTarget.Persisted && ordinaryOwner.gate.permit.revoked == false
        ) {
            val intent = ordinaryOwner.memoryToolIntent
            ordinaryOwner.memoryToolIntent = null
            val access = container.memoryPrivacy.beginToolAccess(
                run.memoryLease, searchMode, memoryToolsSupported, intent,
            )
            if (access != null) {
                val zh = Locale.getDefault().language == "zh"
                val budgets = prefs.memoryBudgets().toMap()
                run.memoryToolZh = zh
                run.memoryToolBudgets = budgets
                run.memoryToolSession = MemoryToolSession(access, memoryRepo, budgets, zh)
                run.memoryProposalSource = freshProposalUser?.let {
                    MemoryProposalSource.fromCommittedUser(identity, it)
                }
            }
        }
        run.searchPermit = when {
            ordinaryOwner != null -> ordinaryOwner.searchPermit
            identity.target is ChatTarget.Temporary -> temporarySearchPermit
            else -> run.searchPermit
        }
        if (searchMode == SearchMode.OFF ||
            (identity.target is ChatTarget.Temporary && baseState.searchMode == SearchMode.OFF)
        ) run.searchPermit.revoke()
        run.requestTrace = trace
        val historyContents = try {
            ConversationTree.activePath(baseState.allMessages, placeholder.id)
                .filter { it.id != placeholder.id && it.role == Role.ASSISTANT && it.status == MessageStatus.COMPLETED }
                .map { it.content }
        } catch (_: Exception) {
            contextMessages.filter { it.role == "assistant" }.map { it.content }
        }
        run.citationRegistry = SearchSources.registryFromHistory(historyContents, includeToolMessages = false)
        messageRuns[placeholder.id] = run
        if (ordinaryOwner == null) activeRun = run else {
            check(ordinaryOwner.identity == identity)
            ordinaryOwner.run = run
        }
        publish()
        return run
    }

    // ---------------------------------------------------------------------------------
    // Rendering snapshot
    // ---------------------------------------------------------------------------------

    private fun publish() {
        val target = visibleTarget()
        val binding = ordinaryBinding(target)
        val birth = visibleFirstDraftBinding()
        val run = visibleRun()
        val base = baseState.copy(
            draftToken = visibleDraft().token,
            activeTarget = target,
            activeRunIdentity = binding?.identity ?: activeRun?.identity?.takeUnless {
                it.target is ChatTarget.Temporary && it.target != target
            },
            canImportAttachments = temporaryTarget == null,
            ordinaryRunStates = ordinaryStates(),
            ordinaryRunLimit = ordinaryRegistry.limit,
            ordinaryActiveCount = ordinaryRegistry.activeCount,
            ordinaryQueuedCount = ordinaryRegistry.queuedCount,
            firstDraftAttemptId = birth?.reservation?.attempt?.attemptId,
            firstDraftPhase = birth?.let {
                ordinaryRegistry.stateForFirstDraft(it.reservation)?.phase
                    ?: ConversationRunPhase.CANCELLING
            },
            canEnterTemporary = baseState.loaded && screenForeground && temporaryTarget == null && !isBusy(),
            generationSaving = generationSaveGate.pending,
            liveReasoningPlainLength = null,
            liveSourceCount = 0,
        )
        if (run != null && (binding == null || binding.collecting)) {
            val reasoning = run.reasoning.toString()
            val live = run.baseMessage.copy(
                content = run.content.toString(),
                reasoningContent = reasoning.takeIf { it.isNotEmpty() } ?: run.baseMessage.reasoningContent,
                status = MessageStatus.STREAMING,
                usage = usageWithMetrics(run, run.usage ?: run.baseMessage.usage),
            )
            val hint = run.reasoning.plainLength?.takeIf { it > 0 && it == reasoning.length }
            _state.value = derive(base.copy(liveReasoningPlainLength = hint,
                liveSourceCount = run.searchResults.size), live, run.messageId,
                busy = true, searching = run.searching)
            run.work.published(android.os.SystemClock.elapsedRealtime())
        } else {
            // Queued or preparing is locally busy but not a streaming reply.
            // An ordinary stream in another conversation does not disable the
            // current persisted conversation's composer.
            _state.value = derive(
                base,
                streamingMessage = null,
                streamingMessageId = null,
                busy = visibleBusy(),
                searching = false,
            )
        }
    }

    private fun derive(
        base: ChatUiState,
        streamingMessage: MessageNode?,
        streamingMessageId: String?,
        busy: Boolean,
        searching: Boolean,
    ): ChatUiState {
        val snapshot = treeCache.resolve(base.allMessages, base.conversation?.activeLeafId)
        var path = snapshot.path
        var branchInfo = snapshot.branchInfo
        if (streamingMessage != null) {
            if (path.lastOrNull()?.id == streamingMessage.id) {
                // The common streaming case: only the last node's content changed.
                path = replaceLast(path, streamingMessage)
            } else if (base.allMessages.none { it.id == streamingMessage.id }) {
                val withLive = base.allMessages + streamingMessage
                path = ConversationTree.activePath(withLive, base.conversation?.activeLeafId)
                branchInfo = ChatBranches.compute(withLive, path)
            } else if (path.any { it.id == streamingMessage.id }) {
                path = path.map { if (it.id == streamingMessage.id) streamingMessage else it }
            }
        }
        val selectedModel = base.modelsByProfile[base.selectedProfileId]
            ?.firstOrNull { it.modelId == base.selectedModelId }
        val generation = base.generationParams
        val selectedProtocol = base.profiles.firstOrNull { it.id == base.selectedProfileId }?.protocol
        val nextBudget = ContextBudgetPresentationPolicy.plan(selectedProtocol, selectedModel, generation)
        val contextUsage = usageTracker.contextUsage(
            displayPath = path,
            // Only the saved historical path is estimated, not each changing
            // live stream tail. Reported previous reply tokens are separate.
            estimatePath = snapshot.path,
            allMessages = base.allMessages,
            activeLeafId = base.conversation?.activeLeafId,
            model = selectedModel,
            maxMessages = generation.maxMessages?.takeIf { it > 0 },
            attachmentMetrics = attachmentMetrics,
            nextBudget = nextBudget,
        )
        val sessionUsage = usageTracker.sessionUsage(base.allMessages, streamingMessage)
        return base.copy(
            messages = path,
            branchInfo = branchInfo,
            streaming = busy,
            searching = searching,
            streamingMessageId = streamingMessageId,
            contextUsage = contextUsage,
            sessionUsage = sessionUsage,
        )
    }

    // ---------------------------------------------------------------------------------
    // Small helpers
    // ---------------------------------------------------------------------------------

    /**
     * Whether any message on [path] has an image attachment. Document rows do
     * not require vision support; missing metadata is treated conservatively
     * as containing an image.
     */
    private suspend fun pathHasImages(path: List<MessageNode>): Boolean {
        val nodes = path.filter { it.role == Role.USER && it.attachmentIds.isNotEmpty() }
        if (nodes.isEmpty()) return false
        val expected = nodes.associate { it.id to it.attachmentIds.toHashSet() }
        val stored = io { attachmentRepo.attachmentsForMessages(nodes.map { it.id }) }.getOrNull()
            ?: return true
        return stored.any { row ->
            expected[row.messageId]?.contains(row.id) == true &&
                DocumentKind.fromMimeType(row.mimeType) == null
        }
    }

    /**
     * Builds the request context with image parts and extracted document text.
     * Attachment metadata is loaded for the whole candidate path to keep budget
     * selection conservative; document files are read only for messages that
     * survive selection, and image bytes only for kept user messages.
     */
    private suspend fun buildImageContext(
        path: List<MessageNode>,
        maxInputTokens: Int,
        maxMessages: Int? = null,
        extraAttachments: Map<String, List<Attachment>> = emptyMap(),
    ): ChatContext {
        val messagesWithAttachments = path.filter { it.attachmentIds.isNotEmpty() }
        if (messagesWithAttachments.isEmpty() && extraAttachments.isEmpty()) {
            return ContextBudget.buildContext(
                path,
                maxInputTokens = maxInputTokens,
                maxMessages = maxMessages,
            )
        }
        // attachmentsForMessages queries by message id; message.attachmentIds holds attachment ids.
        val expectedIdsByMessage = messagesWithAttachments.associate {
            it.id to it.attachmentIds.toHashSet()
        }
        val stored = if (messagesWithAttachments.isEmpty()) {
            emptyList()
        } else {
            io {
                attachmentRepo.attachmentsForMessages(messagesWithAttachments.map { it.id })
            }.getOrElse { emptyList() }
        }
        val pathIds = path.map { it.id }.toHashSet()
        val byMessage = LinkedHashMap<String, MutableList<Attachment>>()
        for (row in stored) {
            if (row.messageId in pathIds &&
                expectedIdsByMessage[row.messageId]?.contains(row.id) == true
            ) {
                byMessage.getOrPut(row.messageId) { ArrayList() }.add(row)
            }
        }
        for ((messageId, rows) in extraAttachments) {
            if (messageId in pathIds) byMessage[messageId] = rows.toMutableList()
        }
        if (byMessage.isEmpty()) {
            return ContextBudget.buildContext(
                path,
                maxInputTokens = maxInputTokens,
                maxMessages = maxMessages,
            )
        }
        val imageCounts = HashMap<String, Int>()
        val documentCounts = HashMap<String, Int>()
        val documentEstimates = HashMap<String, List<Int>>()
        for ((messageId, rows) in byMessage) {
            var images = 0
            val estimates = ArrayList<Int>()
            for (row in rows) {
                if (DocumentKind.fromMimeType(row.mimeType) != null) {
                    val length = try {
                        File(row.localPath).length()
                    } catch (_: SecurityException) {
                        0L
                    }
                    if (length > 0L) {
                        estimates.add(
                            ((length + 2L) / 3L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        )
                    }
                } else {
                    images++
                }
            }
            if (images > 0) imageCounts[messageId] = images
            if (estimates.isNotEmpty()) {
                documentCounts[messageId] = estimates.size
                documentEstimates[messageId] = estimates
            }
        }
        if (imageCounts.isEmpty() && documentCounts.isEmpty()) {
            return ContextBudget.buildContext(
                path,
                maxInputTokens = maxInputTokens,
                maxMessages = maxMessages,
            )
        }
        val first = ContextBudget.buildContext(
            path,
            maxInputTokens = maxInputTokens,
            imageCountByMessageId = imageCounts,
            maxMessages = maxMessages,
            documentCountByMessageId = documentCounts,
            documentTokenEstimatesByMessageId = documentEstimates,
        )
        val kept = first.keptMessageIds.toHashSet()
        val images = HashMap<String, List<WireImage>>()
        val documents = HashMap<String, List<DocumentContent>>()
        for ((messageId, rows) in byMessage) {
            if (messageId !in kept) continue
            val wire = ArrayList<WireImage>(rows.size)
            val docs = ArrayList<DocumentContent>()
            for (row in rows) {
                val documentKind = DocumentKind.fromMimeType(row.mimeType)
                if (documentKind != null) {
                    val text = attachmentStore.readDocumentText(row.localPath) ?: continue
                    docs.add(DocumentContent(row.displayName, documentKind, text))
                } else {
                    val data = attachmentStore.readBase64(row.localPath) ?: continue
                    wire.add(WireImage(row.mimeType, data))
                }
            }
            if (wire.isNotEmpty()) images[messageId] = wire
            if (docs.isNotEmpty()) documents[messageId] = docs
        }
        return ContextBudget.buildContext(
            path = path,
            maxInputTokens = maxInputTokens,
            imageCountByMessageId = imageCounts,
            imagesByMessageId = images,
            maxMessages = maxMessages,
            documentsByMessageId = documents,
            documentCountByMessageId = documentCounts,
            documentTokenEstimatesByMessageId = documentEstimates,
        )
    }

    private suspend fun clearPendingLocked() {
        if (temporaryTarget != null) return
        container.memoryPrivacy.clearDraftTools(draftSession.current.token)
        draftSession.rotateScope()
        publishDraft()
        val pending = baseState.pendingAttachments
        if (pending.isEmpty()) return
        baseState = baseState.copy(pendingAttachments = emptyList())
        withContext(NonCancellable + Dispatchers.IO) {
            for (item in pending) deletePendingFileIfUnreferenced(item)
        }
    }

    /** A failed/uncertain receipt never authorizes deleting a file a saved row owns. */
    private suspend fun deletePendingFileIfUnreferenced(item: PendingAttachment) {
        // An unresolved commit may still own this exact pending file. Do not
        // treat one currently empty lookup as a confirmed failed transaction.
        if (unconfirmedTurns.values.any { turn ->
                turn.plan.attachments.any { it.id == item.id || it.localPath == item.localPath }
            }) return
        if (io { conversationRepo.hasAttachmentReference(item.localPath) }.getOrNull() == false) {
            io { attachmentStore.delete(item.localPath) }
        }
    }

    private fun attachmentErrorMessage(throwable: Throwable?): String {
        val res = when ((throwable as? AttachmentException)?.error) {
            AttachmentError.TOO_MANY -> R.string.chat_attachment_limit
            AttachmentError.UNSUPPORTED_TYPE -> R.string.chat_attachment_unsupported
            AttachmentError.INPUT_TOO_LARGE, AttachmentError.OUTPUT_TOO_LARGE -> R.string.chat_attachment_too_large
            AttachmentError.CORRUPT_IMAGE, AttachmentError.MISSING_FILE -> R.string.chat_attachment_corrupt
            AttachmentError.DOCUMENT_UNSUPPORTED -> R.string.chat_attachment_pdf_unsupported
            AttachmentError.DOCUMENT_EMPTY -> R.string.chat_attachment_document_empty
            AttachmentError.CORRUPT_DOCUMENT -> R.string.chat_attachment_document_corrupt
            else -> R.string.chat_attachment_failed
        }
        return str(res)
    }

    private fun PendingAttachment.toAttachment(conversationId: String, messageId: String, now: Long): Attachment =
        Attachment(
            id = id,
            conversationId = conversationId,
            messageId = messageId,
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            localPath = localPath,
            createdAt = now,
        )

    private fun userNode(
        conversationId: String,
        parentId: String?,
        text: String,
        createdAt: Long,
        attachmentIds: List<String> = emptyList(),
        id: String = UUID.randomUUID().toString(),
    ): MessageNode =
        MessageNode(
            id = id,
            conversationId = conversationId,
            parentId = parentId,
            role = Role.USER,
            content = text,
            status = MessageStatus.COMPLETED,
            createdAt = createdAt,
            updatedAt = createdAt,
            attachmentIds = attachmentIds,
        )

    private fun assistantNode(
        conversationId: String,
        parentId: String?,
        profileId: String,
        modelId: String,
        createdAt: Long,
        id: String = UUID.randomUUID().toString(),
        initialStatus: MessageStatus = MessageStatus.STREAMING,
    ): MessageNode = MessageNode(
        id = id,
        conversationId = conversationId,
        parentId = parentId,
        role = Role.ASSISTANT,
        content = "",
        modelId = modelId,
        profileId = profileId,
        status = initialStatus,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    private fun nextCreatedAt(messages: List<MessageNode>, now: Long): Long {
        val newest = messages.maxOfOrNull { it.createdAt } ?: return now
        return maxOf(now, newest + 1L)
    }

    private fun replaceMessage(list: List<MessageNode>, message: MessageNode): List<MessageNode> {
        var replaced = false
        val result = ArrayList<MessageNode>(list.size + 1)
        for (node in list) {
            if (node.id == message.id) {
                result.add(message)
                replaced = true
            } else {
                result.add(node)
            }
        }
        if (!replaced) result.add(message)
        return result
    }

    private fun replaceLast(list: List<MessageNode>, last: MessageNode): List<MessageNode> {
        if (list.isEmpty()) return listOf(last)
        val result = ArrayList<MessageNode>(list.size)
        result.addAll(list.subList(0, list.size - 1))
        result.add(last)
        return result
    }

    private fun showNoticeAsync(notice: ChatNotice) {
        val draftToken = visibleDraft().token
        viewModelScope.launch { showDraftNotice(draftToken, notice) }
    }

    private fun upsertConversation(list: List<Conversation>, conversation: Conversation): List<Conversation> {
        val result = ArrayList<Conversation>(list.size + 1)
        result.add(conversation)
        for (item in list) {
            if (item.id != conversation.id) result.add(item)
        }
        return result
    }

    private fun str(@StringRes id: Int): String = app.getString(id)

    private suspend fun refreshAttachmentMetrics(conversationId: String?) {
        if (conversationId == null || temporaryTarget != null) {
            attachmentMetrics = AttachmentContextMetrics.Empty
            return
        }
        attachmentMetrics = io {
            val rows = attachmentRepo.attachmentsForConversation(conversationId)
            withContext(Dispatchers.IO) { AttachmentContextMetrics.from(rows) }
        }.getOrNull() ?: AttachmentContextMetrics.Empty
    }

    private suspend fun <T> io(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private class SelectedModel(
        val profileId: String,
        val modelId: String,
        val profile: ApiProfile,
        val budgetLimits: ProviderBudgetLimits,
        val capabilities: ModelCapabilities,
    )

    private class StreamingRun(
        val conversationId: String,
        val identity: RunIdentity,
        val managedOrdinary: Boolean,
        val baseMessage: MessageNode,
        val memoryQuery: String?,
        val requestedPage: String?,
        // The selected immutable route never changes during a turn. Avoid
        // repeating URI parsing and SHA-256/hex formatting on every publish.
        val routeLabel: String,
        val routeFingerprint: String?,
        var request: ChatRequest,
        val job: Job?,
        val searchMode: SearchMode,
        val maxInputTokens: Int,
        val outputLimitTokens: Int?,
        val automaticOutput: Boolean,
        val contextDroppedCount: Int,
        val estimatedInputTokens: Int,
        val contextRemainingTokens: Int,
        val droppedSummary: String?,
    ) {
        val messageId: String get() = baseMessage.id
        val content = StreamTextBuffer()
        val reasoning = StreamTextBuffer(trackPlain = true)
        val work = StreamWorkCadence()
        var usage: TokenUsage? = null
        var finishReason: String? = null
        var terminalObserved: Boolean = false
        var error: ChatEvent.Error? = null
        var searching: Boolean = false
        var searchPermit = DispatchPermit()
        var authorizedSearchDestination: SearchDestinationGrant? = null
        var memoryLease: MemoryReadLease? = null
        var memoryToolSession: MemoryToolSession? = null
        var memoryToolZh: Boolean? = null
        var memoryToolBudgets: Map<MemoryScope, MemoryBudget>? = null
        var memoryToolsSupported: Boolean? = null
        var memoryProposalSource: MemoryProposalSource? = null
        val memoryToolRound = MemoryToolRoundAuthorization()
        val toolRouter = TurnToolRouter()
        var webEligible = false
        var queryWithheld = false
        var protectSearchTerms = false
        var toolFallback = false
        var memoryLookups = 0
        var memoryProposals = 0
        var freeSearchUsed = false
        var sourceLimit = MAX_TOOL_SOURCES
        val searchDiagnostics = SearchTurnDiagnostics()
        var searchCandidates = 0
        var searchCountUnknown = false
        var searchElapsedMs = 0L
        val filteredQueries = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val bingRetried = java.util.concurrent.atomic.AtomicBoolean(false)
        var searchResults: List<SearchResult> = emptyList()
        var toolMarkupWithoutAnswer = false
        var blockedLinkNotice: ChatNotice? = null
        var searchWarning: ChatNotice? = null
        var searchWarningDismissed: Boolean = false
        var stopRequested: Boolean = false
        var awaitingFirstContent: Boolean = true
        var ticker: Job? = null
        var persister: Job? = null
        var requestTrace: RequestTrace? = null
        // These flags are only for proving a local dispatch pause had no output;
        // displayed timing is observed at the actual protocol callback.
        var sawDataEvent = false
        var sawContentEvent = false
        var toolsEnabled: Boolean = false
        var searchAttempted: Boolean = false
        var hasImages: Boolean = false
        var estimatedRequestTokens: Int = 0
        var citationRegistry: SearchSources.CitationRegistry = SearchSources.CitationRegistry()
    }

    private fun usageWithMetrics(run: StreamingRun, usage: TokenUsage?): TokenUsage? {
        val timing = run.requestTrace?.report()
        val phases = timing?.legacy
        val precise = timing?.details?.takeIf { it.valid() }
        val hasPhases = phases != null && (
            phases.dnsMs != null || phases.connectMs != null || phases.tlsMs != null ||
                phases.requestBodyMs != null || phases.responseHeadersMs != null ||
                phases.responseIdPrefix != null || phases.upstreamMs != null
            )
        val hasMeasurements = precise != null ||
            hasPhases ||
            usage != null
        if (usage == null && !hasMeasurements &&
            !run.toolsEnabled && !run.searchAttempted && !run.hasImages
        ) {
            return null
        }
        val base = usage ?: TokenUsage()
        val actualPrompt = usage?.promptTokens
        // Provider usage can sum across several model calls; the last fit is
        // not an estimate of that aggregate. Leave the comparison unknown.
        val estimatedPrompt = (run.estimatedRequestTokens.takeIf { it > 0 } ?: run.estimatedInputTokens)
            .takeIf { (precise?.attempts?.size ?: 0) <= 1 && (precise?.omittedAttempts ?: 0) == 0 }
        val deltaTokens = if (actualPrompt != null && estimatedPrompt != null) estimatedPrompt - actualPrompt else null
        val deltaPercent = if (actualPrompt != null && actualPrompt > 0 && estimatedPrompt != null)
            (estimatedPrompt - actualPrompt).toDouble() * 100.0 / actualPrompt else null
        return base.copy(
            // Legacy fields refer to the SAME last model attempt. Whole-turn
            // and per-kind presentation timings are stored separately.
            firstSseMs = phases?.firstDataMs,
            firstTokenMs = phases?.firstAnswerMs,
            renderLatencyMs = precise?.takeIf { it.attempts.size == 1 }?.answerBindMs,
            latency = precise,
            dnsMs = phases?.dnsMs,
            connectMs = phases?.connectMs,
            tlsMs = phases?.tlsMs,
            requestBodyMs = phases?.requestBodyMs,
            responseHeadersMs = phases?.responseHeadersMs,
            toolsEnabled = run.toolsEnabled,
            searchAttempted = run.searchAttempted,
            memoryLookups = run.memoryLookups.takeIf { run.memoryToolSession != null },
            memoryProposals = run.memoryProposals.takeIf { run.memoryToolSession != null },
            hasImages = run.hasImages,
            protocol = run.request.profile.protocol.name,
            channel = run.routeLabel,
            sessionFingerprint = run.routeFingerprint,
            responseIdPrefix = phases?.responseIdPrefix,
            upstreamMs = phases?.upstreamMs,
            estimatedPromptTokens = estimatedPrompt?.takeIf { it > 0 },
            promptDeltaTokens = deltaTokens,
            promptDeltaPercent = deltaPercent,
        )
    }

    private fun channelLabel(profile: ApiProfile): String {
        val host = runCatching { URI(profile.baseUrl).host }.getOrNull()?.takeIf { it.isNotBlank() }
        val name = profile.name.trim().takeIf { it.isNotEmpty() }
        val label = when {
            name != null && host != null && !name.contains(host, ignoreCase = true) -> "$name ($host)"
            name != null -> name
            host != null -> host
            else -> profile.protocol.name
        }
        return label.take(64)
    }

    private fun sessionFingerprint(conversationId: String): String? {
        if (conversationId.isBlank()) return null
        return runCatching {
            MessageDigest.getInstance("SHA-256")
                .digest(conversationId.toByteArray(Charsets.UTF_8))
                .take(4)
                .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        }.getOrNull()
    }

    private companion object {
        const val DRAFT_TEXT_KEY = "composer_draft_text"
        /** UI publish interval while streaming (≈30 fps). */
        const val STREAM_TICK_MS = 32L

        /** Minimum gap between intermediate database snapshots while streaming. */
        const val STREAM_PERSIST_MS = 250L

        const val WEB_SEARCH_TOOL_NAME = SearchRoundAuthorization.TOOL_NAME
        const val MAX_TOOL_CALLS_PER_ROUND = SearchRoundAuthorization.MAX_CALLS
        const val MAX_TOOL_SOURCES = 8


    }
}

/** Track only diagnostic codes for this turn. Parallel calls can finish in
 * any order. Decide once, using the evidence actually retained for the model. */
internal class SearchTurnDiagnostics {
    private val emptyReasons = mutableSetOf<String>()
    private var disabled = false
    private var proxy = false
    var linkIssue: Int? = null
        private set

    fun record(
        reason: String?, notes: List<String>, citation: Boolean, userLink: Boolean, explicitRead: Boolean,
    ) {
        if (userLink && reason != null) {
            linkIssue = when (reason) {
                "link_unavailable" -> R.string.aggregate_link_unavailable
                "unsupported_provider" -> R.string.aggregate_link_provider
                "disabled" -> R.string.aggregate_disabled
                "proxy" -> R.string.aggregate_proxy
                "ineligible_url", "redirect", "oversize", "attachment", "robots", "unsupported_type" -> R.string.aggregate_page_rejected
                "timeout", "budget_exhausted", "network", "bad_response", "http_error" -> R.string.aggregate_page_request
                else -> R.string.aggregate_link_unverified
            }
            return
        }
        if (!citation && reason != null) emptyReasons += reason
        // A missed search has no page to read. Opening settings will not fix it.
        if (citation || (explicitRead && reason == null)) {
            if ("disabled" in notes) disabled = true
            if ("proxy" in notes) proxy = true
        }
    }

    fun message(retained: List<SearchResult>, free: Boolean): Int? = when {
        retained.any { it.bodyExcerpt != null } -> null
        retained.isEmpty() && linkIssue != null -> linkIssue
        retained.isEmpty() && emptyReasons.isEmpty() -> null
        retained.isEmpty() -> emptyMessage(emptyReasons.singleOrNull(), free)
        disabled -> R.string.aggregate_disabled
        proxy -> R.string.aggregate_proxy
        else -> null
    }

    companion object {
        fun opensSettings(@StringRes message: Int) =
            message == R.string.aggregate_disabled || message == R.string.aggregate_link_provider

        @StringRes
        fun emptyMessage(reason: String?, free: Boolean): Int = when (reason) {
            "no_hits" -> R.string.chat_search_zero_hits
            "no_usable_results" -> if (free) R.string.chat_free_insufficient else R.string.chat_search_filtered
            "site_no_match" -> R.string.aggregate_site_no_match
            "date_unverified_or_outside_range" -> R.string.aggregate_date_missing
            "version_unverified" -> R.string.aggregate_version_unverified
            "language_unverified" -> R.string.aggregate_language_unverified
            "candidate_unverified", "weak_candidates" -> R.string.aggregate_candidate_unverified
            else -> R.string.chat_search_filtered
        }
    }
}
