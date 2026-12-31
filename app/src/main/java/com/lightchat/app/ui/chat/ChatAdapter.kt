package com.lightchat.app.ui.chat

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.text.Selection
import android.text.Spannable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.R
import com.lightchat.app.markdown.MarkdownView
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import android.text.method.LinkMovementMethod

/**
 * Stable 64-bit row id for RecyclerView. [String.hashCode] is only 32 bits and starts
 * colliding across UUID-like message ids, which breaks stable-id anchoring; FNV-1a over
 * the UTF-16 chars is deterministic, order-sensitive and never returns NO_ID (0).
 */
internal fun stableRowId(id: String): Long {
    var hash = -3750763034362895579L // 0xCBF29CE484222325
    for (ch in id) {
        hash = hash xor ch.code.toLong()
        hash *= 1099511628211L // 0x00000100000001B3
    }
    return if (hash == 0L) 1L else hash
}

/**
 * Renders the active message path. One entry per message node; branch controls come
 * from [BranchInfo], which is computed per visible node by the ViewModel.
 *
 * Updates preserve unchanged projected rows and notify exact changed ranges. Verified
 * append inserts only the suffix; incompatible branch/owner/role changes reset safely.
 * Rows keep stable ids (the node id hash) so the list keeps its scroll anchor.
 */
internal class ChatAdapter(
    private val callbacks: Callbacks,
    private val imageScope: CoroutineScope? = (callbacks as? LifecycleOwner)?.lifecycleScope,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface Callbacks {
        fun onCopyClicked(target: ChatTarget?, message: MessageNode)
        fun onReadReceivedText(target: ChatTarget?, message: MessageNode, reasoning: Boolean)
        fun onRegenerateClicked(target: ChatTarget?, message: MessageNode)
        fun onEditClicked(target: ChatTarget?, message: MessageNode)
        fun onBranchClicked(target: ChatTarget?, messageId: String, siblingId: String)
        fun canObservePresentation(target: ChatTarget?, message: MessageNode): Boolean
        fun onAssistantPresentation(target: ChatTarget?, message: MessageNode, answer: Boolean, drawn: Boolean)
    }

    private var rows: List<ChatRow> = emptyList()
    private var liveReasoningHint: ReasoningPlainHint? = null

    /**
     * Explicit expand/collapse choices per reasoning block. Absent means the default:
     * collapsed, leaving a single summary line until the user opens the block.
     * Bounded because message ids are per conversation and never reused.
     */
    private val reasoningChoices = HashMap<MessageHolderKey, Boolean>()
    private val attachedAssistants = LinkedHashSet<AssistantHolder>()
    private var waitingLabel: String? = null
    private var waitingMessageId: String? = null

    /**
     * Expand/collapse choices for a message's source appendix, keyed by message
     * id. Absent means collapsed (including while streaming).
     */
    private val sourceChoices = HashMap<MessageHolderKey, Boolean>()
    private val usageDetailsChoices = TechnicalDetailsExpansion<MessageHolderKey>()

    /** Independent first visible reasoning/answer bind and actual draw observations. */
    private val imageStrips = java.util.WeakHashMap<SentImageStrip, Unit>()
    private val presentationObservations = FirstPresentationObservations()

    init {
        setHasStableIds(true)
    }

    fun submit(
        target: ChatTarget?,
        messages: List<MessageNode>,
        branchInfo: Map<String, BranchInfo>,
        streamingMessageId: String?,
        busy: Boolean,
        liveReasoningPlainLength: Int? = null,
    ) {
        liveReasoningHint = if (streamingMessageId != null && liveReasoningPlainLength != null &&
            liveReasoningPlainLength > 0) {
            ReasoningPlainHint(MessageHolderKey(target, streamingMessageId), liveReasoningPlainLength)
        } else null
        val update = ChatRowProjection.update(rows, target, messages, branchInfo, streamingMessageId, busy)
        if (ChatRowChange.Reset in update.changes) clearImages()
        rows = update.rows
        for (change in update.changes) {
            when (change) {
                is ChatRowChange.Changed -> notifyItemRangeChanged(change.start, change.count)
                is ChatRowChange.Inserted -> notifyItemRangeInserted(change.start, change.count)
                ChatRowChange.Reset -> notifyDataSetChanged()
            }
        }
    }

    /**
     * Drop the raw per-message references when this adapter has been detached
     * for a private ownership transition. The caller also clears the old pool.
     */
    fun clearAfterPrivateDetach() {
        clearImages()
        rows = emptyList()
        liveReasoningHint = null
        reasoningChoices.clear()
        sourceChoices.clear()
        usageDetailsChoices.clear()
        presentationObservations.clear()
        attachedAssistants.clear()
        waitingLabel = null
        waitingMessageId = null
    }

    private fun clearImages() {
        imageStrips.keys.toList().forEach { it.clear() }
        imageStrips.clear()
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is AssistantHolder) attachedAssistants.add(holder)
    }

    /** True while a stored reasoning block is still the only visible output of a live turn. */
    fun hasActiveThinking(): Boolean = rows.any { row -> isActiveThinking(row) }

    private fun isActiveThinking(row: ChatRow): Boolean =
        row.streaming && row.message.content.isBlank() &&
            ReasoningDisclosureRules.hasReasoning(row.message.reasoningContent.orEmpty())

    private fun bindReasoningAnimation(holder: AssistantHolder, active: Boolean) {
        holder.reasoningLabel.setShimmerEnabled(active)
        val target = if (active) View.VISIBLE else View.GONE
        if (holder.thinkingDots.visibility != target) holder.thinkingDots.visibility = target
    }

    /** Updates only the one-line reasoning summary; never re-binds the row. */
    fun tickThinkingLabels(nowMillis: Long) {
        if (attachedAssistants.isEmpty()) return
        for (holder in attachedAssistants) {
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) continue
            val row = rows.getOrNull(position) ?: continue
            if (row.message.role != Role.ASSISTANT) continue
            bindReasoningAnimation(holder, isActiveThinking(row))
            val label = reasoningHeaderLabel(holder.itemView.context, row, nowMillis)
            if (holder.reasoningLabel.text.toString() != label) holder.reasoningLabel.text = label
        }
    }

    private fun reasoningHeaderLabel(context: Context, row: ChatRow, nowMillis: Long): String {
        val message = row.message
        if (isActiveThinking(row)) {
            val started = message.createdAt
            val seconds = if (started > 0L && nowMillis >= started) {
                (nowMillis - started) / 1000L
            } else 0L
            return context.getString(R.string.chat_reasoning_progress, seconds)
        }
        return context.getString(R.string.chat_reasoning_title)
    }

    /**
     * Shows the waiting pill inside the assistant row that is waiting, or hides it.
     * Label-only ticks update the attached holder's text without re-binding the row.
     */
    fun setWaiting(label: String?, messageId: String?) {
        if (waitingLabel == label && waitingMessageId == messageId) return
        waitingLabel = label
        waitingMessageId = messageId
        if (attachedAssistants.isEmpty()) return
        val targetId = if (label != null) waitingTargetId() else null
        for (holder in attachedAssistants) {
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) continue
            val row = rows.getOrNull(position) ?: continue
            if (row.message.role != Role.ASSISTANT) continue
            val show = label != null && row.message.id == targetId
            val wasShowing = holder.waitingPill.visibility == View.VISIBLE
            if (!show && !wasShowing) continue
            holder.waitingPill.visibility = if (show) View.VISIBLE else View.GONE
            val text = if (show) label.orEmpty() else ""
            if (holder.waitingLabel.text.toString() != text) holder.waitingLabel.text = text
            if (show) {
                holder.status.text = ""
                holder.status.visibility = View.GONE
            } else {
                bindStatus(holder, holder.itemView.context, row.message)
            }
        }
    }

    private fun waitingTargetId(): String? {
        val id = waitingMessageId
        if (id != null && rows.any { it.message.id == id && canHostWaitingPill(it) }) return id
        val index = rows.indexOfLast(::canHostWaitingPill)
        return if (index >= 0) rows[index].message.id else null
    }

    private fun canHostWaitingPill(row: ChatRow): Boolean =
        row.message.role == Role.ASSISTANT &&
            row.message.content.isBlank() &&
            row.message.reasoningContent.isNullOrBlank() &&
            (row.message.status == MessageStatus.PENDING || row.message.status == MessageStatus.STREAMING)

    override fun getItemCount(): Int = rows.size

    override fun getItemId(position: Int): Long = stableRowId(rows[position].message.id)

    override fun getItemViewType(position: Int): Int =
        if (rows[position].message.role == Role.USER) TYPE_USER else TYPE_ASSISTANT

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_USER) {
            UserHolder(inflater.inflate(R.layout.item_message_user, parent, false))
        } else {
            AssistantHolder(inflater.inflate(R.layout.item_message_assistant, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        when (holder) {
            is UserHolder -> {
                val bound = holder.binding.bind(row.key)
                if (bound.resetFields) clearUserFields(holder)
                bindUser(holder, row, bound.ticket)
            }
            is AssistantHolder -> {
                val bound = holder.binding.bind(row.key)
                if (bound.resetFields) clearAssistantFields(holder)
                bindAssistant(holder, row, bound.ticket)
            }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is UserHolder -> if (holder.binding.recycle()) clearUserFields(holder)
            is AssistantHolder -> if (holder.binding.recycle()) {
                attachedAssistants.remove(holder)
                clearAssistantFields(holder)
                holder.body.clearForRecycle()
            }
        }
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is UserHolder) holder.images.closeViewer()
        if (holder is AssistantHolder) {
            attachedAssistants.remove(holder)
            stopPresentationMotion(holder.body)
            stopPresentationMotion(holder.reasoningText)
        }
        super.onViewDetachedFromWindow(holder)
    }

    private fun isCurrentAction(
        holder: RecyclerView.ViewHolder,
        binding: MessageHolderBinding,
        ticket: MessageHolderBinding.Ticket,
    ): Boolean = holder.itemView.isAttachedToWindow && binding.isCurrent(ticket)

    private fun ownedAction(
        holder: RecyclerView.ViewHolder,
        binding: MessageHolderBinding,
        ticket: MessageHolderBinding.Ticket,
        action: () -> Unit,
    ): View.OnClickListener = View.OnClickListener {
        if (isCurrentAction(holder, binding, ticket)) action()
    }

    private fun clearSelectableText(view: TextView) {
        try {
            (view.text as? Spannable)?.let { Selection.removeSelection(it) }
            if (view.isFocused) view.clearFocus()
        } catch (_: RuntimeException) {
            // Still replace the outgoing buffer on platform editor edge cases.
        }
        view.text = ""
        view.scrollTo(0, 0)
    }

    private fun clearUserFields(holder: UserHolder) {
        clearSelectableText(holder.text)
        holder.text.visibility = View.GONE
        holder.images.clear()
        imageStrips.remove(holder.images)
        holder.status.text = ""
        holder.status.visibility = View.GONE
        holder.actions.visibility = View.GONE
        holder.copy.setOnClickListener(null)
        holder.edit.setOnClickListener(null)
        clearBranchBar(holder.branch, holder.branchPrev, holder.branchPosition, holder.branchNext)
    }

    private fun clearAssistantFields(holder: AssistantHolder) {
        holder.presentationRevision = null
        holder.body.onPresentationDraw = null
        holder.reasoningText.onPresentationDraw = null
        stopPresentationMotion(holder.body)
        stopPresentationMotion(holder.reasoningText)
        holder.reasoningHeader.visibility = View.GONE
        holder.reasoningHeader.contentDescription = null
        holder.reasoningHeader.setOnClickListener(null)
        holder.reasoningLabel.text = ""
        bindReasoningAnimation(holder, false)
        holder.reasoningChevron.rotation = 0f
        holder.reasoningText.visibility = View.GONE
        holder.reasoningText.tag = null
        clearSelectableText(holder.reasoningText)
        holder.reasoningPreview.clear()
        holder.reasoningNotice.text = ""
        holder.reasoningNotice.visibility = View.GONE
        holder.reasoningFull.visibility = View.GONE
        holder.reasoningFull.setOnClickListener(null)
        holder.answerRender.clear()
        holder.answerNotice.text = ""
        holder.answerNotice.visibility = View.GONE
        holder.answerFull.visibility = View.GONE
        holder.answerFull.setOnClickListener(null)
        holder.sources.visibility = View.GONE
        holder.sourcesHeader.contentDescription = null
        holder.sourcesHeader.setOnClickListener(null)
        holder.sourcesChevron.rotation = 0f
        holder.sourcesLabel.text = ""
        holder.sourcesList.movementMethod = null
        holder.sourcesList.text = ""
        holder.sourcesList.visibility = View.GONE
        holder.status.text = ""
        holder.status.visibility = View.GONE
        holder.waitingPill.visibility = View.GONE
        holder.waitingLabel.text = ""
        holder.usage.text = ""
        holder.usage.visibility = View.GONE
        holder.usageToggle.visibility = View.GONE
        holder.usageToggle.contentDescription = null
        holder.usageToggle.setOnClickListener(null)
        holder.actions.visibility = View.GONE
        holder.copy.setOnClickListener(null)
        holder.regenerate.setOnClickListener(null)
        holder.retry.setOnClickListener(null)
        clearBranchBar(holder.branch, holder.branchPrev, holder.branchPosition, holder.branchNext)
        // On cross-owner bind the MarkdownView's tested owner gate clears its
        // own tree. On actual recycle clearForRecycle() explicitly clears it.
    }

    // ---------------------------------------------------------------------------------
    // User row
    // ---------------------------------------------------------------------------------

    private fun bindUser(holder: UserHolder, row: ChatRow, ticket: MessageHolderBinding.Ticket) {
        val message = row.message
        val context = holder.itemView.context
        val hasText = message.content.isNotEmpty()

        if (holder.text.text.toString() != message.content) holder.text.text = message.content
        holder.text.visibility = if (hasText) View.VISIBLE else View.GONE

        if (message.attachmentIds.isNotEmpty()) imageStrips[holder.images] = Unit
        holder.images.bind(imageScope, ticket, message)

        val status = statusOf(context, message)
        if (status == null) {
            holder.status.text = ""
            holder.status.visibility = View.GONE
        } else {
            holder.status.text = status.first
            holder.status.setTextColor(
                ContextCompat.getColor(context, if (status.second) R.color.lc_danger else R.color.lc_text_secondary),
            )
            holder.status.visibility = View.VISIBLE
        }

        holder.actions.visibility = if (hasText && !row.streaming) View.VISIBLE else View.GONE
        holder.copy.visibility = if (hasText) View.VISIBLE else View.GONE
        holder.copy.isEnabled = true
        holder.copy.alpha = 1f
        holder.copy.setOnClickListener(
            if (hasText && !row.streaming) ownedAction(holder, holder.binding, ticket) {
                callbacks.onCopyClicked(row.target, message)
            } else null,
        )

        holder.edit.isEnabled = !row.busy
        holder.edit.alpha = if (row.busy) 0.35f else 1f
        holder.edit.setOnClickListener(
            if (hasText && !row.streaming && !row.busy) ownedAction(holder, holder.binding, ticket) {
                callbacks.onEditClicked(row.target, message)
            } else null,
        )

        bindBranchBar(
            target = row.target,
            messageId = message.id,
            branch = row.branch,
            container = holder.branch,
            previous = holder.branchPrev,
            position = holder.branchPosition,
            next = holder.branchNext,
            enabled = !row.busy,
            ownerGuard = { isCurrentAction(holder, holder.binding, ticket) },
        )
    }

    // ---------------------------------------------------------------------------------
    // Assistant row
    // ---------------------------------------------------------------------------------

    private fun bindAssistant(holder: AssistantHolder, row: ChatRow, ticket: MessageHolderBinding.Ticket) {
        val message = row.message
        val context = holder.itemView.context
        val presentationRevision = Any()
        holder.presentationRevision = presentationRevision

        // Keep reasoning folded until explicitly opened, including during streaming.
        val reasoning = message.reasoningContent.orEmpty().let {
            if (row.streaming || it.length > MAX_INLINE_ANSWER_CHARS) it
            else ToolMarkupFilter.historical(it) { "" }
        }
        val hasReasoning = ReasoningDisclosureRules.hasReasoning(reasoning)
        if (hasReasoning) {
            val expanded = isReasoningExpanded(row)
            holder.reasoningHeader.visibility = View.VISIBLE
            holder.reasoningHeader.contentDescription = context.getString(
                if (expanded) R.string.chat_reasoning_collapse else R.string.chat_reasoning_expand,
            )
            holder.reasoningLabel.text = reasoningHeaderLabel(context, row, System.currentTimeMillis())
            bindReasoningAnimation(holder, isActiveThinking(row))
            holder.reasoningChevron.rotation = if (expanded) 180f else 0f
            if (expanded) {
                val preview = holder.reasoningPreview.update(
                    row.key, reasoning, row.streaming, liveReasoningHint,
                    holdSelection = holder.reasoningText.hasSelection(),
                    terminalIncomplete = message.status == MessageStatus.INTERRUPTED ||
                        message.status == MessageStatus.FAILED || message.status == MessageStatus.CANCELLED,
                ) { tool, fragment -> ReasoningDisplayLabels.tool(context, tool, fragment) }
                when (val change = preview.change) {
                    ReasoningTextChange.None -> Unit
                    is ReasoningTextChange.Replace -> holder.reasoningText.text = change.text
                    is ReasoningTextChange.Append -> {
                        val previousLength = preview.text.length - change.suffix.length
                        val previous = holder.reasoningText.text
                        if (previous.length == previousLength &&
                            preview.text.startsWith(previous.toString())) {
                            holder.reasoningText.append(change.suffix)
                        } else holder.reasoningText.text = preview.text
                    }
                }
                holder.reasoningText.visibility = View.VISIBLE
                val notice = when (preview.mode) {
                    ReasoningViewportMode.FULL -> null
                    ReasoningViewportMode.LEADING -> R.string.chat_reasoning_preview_leading
                    ReasoningViewportMode.LATEST -> R.string.chat_reasoning_preview_latest
                    ReasoningViewportMode.HELD -> R.string.chat_reasoning_preview_held
                }
                val noticeText = notice?.let { context.getString(it, preview.receivedChars) }.orEmpty()
                if (holder.reasoningNotice.text.toString() != noticeText) {
                    holder.reasoningNotice.text = noticeText
                }
                holder.reasoningNotice.visibility = if (notice != null) View.VISIBLE else View.GONE
            } else {
                holder.reasoningText.visibility = View.GONE
                holder.reasoningPreview.clear()
                if (holder.reasoningText.text.isNotEmpty()) clearSelectableText(holder.reasoningText)
                holder.reasoningNotice.visibility = View.GONE
                holder.reasoningNotice.text = ""
            }
            holder.reasoningFull.visibility = if (expanded || reasoning.length > MAX_REASONING_PREVIEW_CHARS) {
                View.VISIBLE
            } else View.GONE
            holder.reasoningFull.setOnClickListener(
                if (holder.reasoningFull.visibility == View.VISIBLE) ownedAction(holder, holder.binding, ticket) {
                    callbacks.onReadReceivedText(row.target, message, reasoning = true)
                } else null,
            )
            holder.reasoningHeader.setOnClickListener(ownedAction(holder, holder.binding, ticket) {
                toggleReasoning(row.key)
            })
        } else {
            holder.reasoningHeader.visibility = View.GONE
            holder.reasoningHeader.contentDescription = null
            holder.reasoningHeader.setOnClickListener(null)
            holder.reasoningLabel.text = ""
            bindReasoningAnimation(holder, false)
            holder.reasoningChevron.rotation = 0f
            holder.reasoningText.visibility = View.GONE
            holder.reasoningPreview.clear()
            holder.reasoningNotice.visibility = View.GONE
            holder.reasoningNotice.text = ""
            holder.reasoningFull.visibility = View.GONE
            holder.reasoningFull.setOnClickListener(null)
            if (holder.reasoningText.tag != null || holder.reasoningText.text.isNotEmpty()) {
                holder.reasoningText.tag = null
                clearSelectableText(holder.reasoningText)
            }
        }

        val rendered = if (!row.streaming && message.status == MessageStatus.COMPLETED) {
            holder.answerRender.update(row.key, message.content)
        } else holder.answerRender.unverified(message.content)
        val answer = if (row.streaming) rendered else rendered.copy(
            markdown = ToolMarkupFilter.historical(rendered.markdown) {
                context.getString(R.string.chat_tool_text_without_answer)
            },
        )
        holder.body.setOwnedMarkdown(ticket.markdownOwner, answer.markdown, streaming = row.streaming && !answer.limited)
        val answerNotice = if (answer.limited) {
            context.getString(R.string.chat_answer_preview_limited, answer.receivedChars)
        } else ""
        if (holder.answerNotice.text.toString() != answerNotice) holder.answerNotice.text = answerNotice
        holder.answerNotice.visibility = if (answer.limited) View.VISIBLE else View.GONE
        holder.answerFull.visibility = if (answer.limited) View.VISIBLE else View.GONE
        holder.answerFull.setOnClickListener(
            if (answer.limited) ownedAction(holder, holder.binding, ticket) {
                callbacks.onReadReceivedText(row.target, message, reasoning = false)
            } else null,
        )
        val visibleAnswer = answer.markdown.isNotBlank() && holder.body.childCount > 0
        val visibleReasoning = holder.reasoningText.visibility == View.VISIBLE &&
            holder.reasoningText.text.isNotBlank()
        bindPresentation(holder, row, ticket, presentationRevision, PresentationKind.ANSWER, holder.body, visibleAnswer) {
            holder.body.onPresentationDraw = it
        }
        bindPresentation(holder, row, ticket, presentationRevision, PresentationKind.REASONING, holder.reasoningText, visibleReasoning) {
            holder.reasoningText.onPresentationDraw = it
        }
        bindSources(holder, answer, row.key, ticket, context)

        val showWaiting = waitingLabel != null && message.id == waitingTargetId()
        holder.waitingPill.visibility = if (showWaiting) View.VISIBLE else View.GONE
        val waitingText = if (showWaiting) waitingLabel.orEmpty() else ""
        if (holder.waitingLabel.text.toString() != waitingText) {
            holder.waitingLabel.text = waitingText
        }
        if (showWaiting) {
            holder.status.text = ""
            holder.status.visibility = View.GONE
        } else {
            bindStatus(holder, context, message)
        }

        val usageUi = usageDetailsChoices.present(row.key, ChatUsageFormatting.hasMessageUsage(message.usage))
        holder.usage.visibility = if (usageUi.expanded) View.VISIBLE else View.GONE
        val usageText = if (usageUi.expanded) ChatUsageFormatting.formatMessageUsage(context, message.usage).orEmpty() else ""
        if (holder.usage.text.toString() != usageText) holder.usage.text = usageText
        holder.usageToggle.visibility = if (usageUi.showToggle) View.VISIBLE else View.GONE
        if (usageUi.showToggle) {
            holder.usageToggle.contentDescription = context.getString(
                if (usageUi.expanded) R.string.chat_usage_details_hide_cd else R.string.chat_usage_details_show_cd,
            )
            holder.usageToggle.setOnClickListener(ownedAction(holder, holder.binding, ticket) {
                val index = rows.indexOfFirst { it.key == row.key }
                if (index >= 0 && ChatUsageFormatting.hasMessageUsage(rows[index].message.usage)) {
                    usageDetailsChoices.toggle(row.key, true)
                    notifyItemChanged(index)
                }
            })
        } else {
            holder.usageToggle.contentDescription = null
            holder.usageToggle.setOnClickListener(null)
        }

        val hasContent = message.content.isNotEmpty()
        val canAct = !row.streaming && !row.busy
        val showCopy = hasContent && !row.streaming
        val showRegenerate = canAct &&
            (message.status == MessageStatus.COMPLETED ||
                message.status == MessageStatus.CANCELLED ||
                message.status == MessageStatus.INTERRUPTED)
        val showRetry = canAct && message.status == MessageStatus.FAILED
        val hasBranch = row.branch?.hasBranches == true && !row.busy

        holder.copy.visibility = if (showCopy) View.VISIBLE else View.GONE
        holder.copy.setOnClickListener(
            if (showCopy) ownedAction(holder, holder.binding, ticket) {
                callbacks.onCopyClicked(row.target, message)
            } else null,
        )

        holder.regenerate.visibility = if (showRegenerate) View.VISIBLE else View.GONE
        holder.regenerate.setOnClickListener(
            if (showRegenerate) ownedAction(holder, holder.binding, ticket) {
                callbacks.onRegenerateClicked(row.target, message)
            } else null,
        )

        holder.retry.visibility = if (showRetry) View.VISIBLE else View.GONE
        holder.retry.setOnClickListener(
            if (showRetry) ownedAction(holder, holder.binding, ticket) {
                callbacks.onRegenerateClicked(row.target, message)
            } else null,
        )

        bindBranchBar(
            target = row.target,
            messageId = message.id,
            branch = if (hasBranch) row.branch else null,
            container = holder.branch,
            previous = holder.branchPrev,
            position = holder.branchPosition,
            next = holder.branchNext,
            enabled = canAct,
            ownerGuard = { isCurrentAction(holder, holder.binding, ticket) },
        )

        val anyAction = showCopy || showRegenerate || showRetry || hasBranch || usageUi.showToggle
        holder.actions.visibility = if (anyAction) View.VISIBLE else View.GONE
    }

    private fun stopPresentationMotion(view: View) {
        if (view.alpha != 1f) {
            view.animate().cancel()
            view.alpha = 1f
        }
    }

    private fun bindPresentation(
        holder: AssistantHolder,
        row: ChatRow,
        ticket: MessageHolderBinding.Ticket,
        revision: Any,
        kind: PresentationKind,
        view: View,
        hasContent: Boolean,
        setDrawCallback: ((() -> Unit)?) -> Unit,
    ) {
        setDrawCallback(null)
        if (!row.streaming || row.message.status != MessageStatus.STREAMING || !hasContent) {
            stopPresentationMotion(view)
            return
        }
        fun observe(stage: PresentationStage): Boolean {
            if (presentationObservations.reported(row.key, kind, stage)) return false
            val holderCurrent = holder.binding.isCurrent(ticket) && holder.presentationRevision === revision
            val rowCurrent = holderCurrent && rows.getOrNull(holder.bindingAdapterPosition) == row
            val visible = rowCurrent && view.isAttachedToWindow && view.isShown &&
                view.windowVisibility == View.VISIBLE && view.alpha > 0f &&
                view.getGlobalVisibleRect(Rect()) && callbacks.canObservePresentation(row.target, row.message)
            if (!presentationObservations.record(row.key, kind, stage,
                    PresentationEvidence(row.streaming, holderCurrent, rowCurrent, hasContent, visible))) return false
            callbacks.onAssistantPresentation(row.target, row.message,
                answer = kind == PresentationKind.ANSWER, drawn = stage == PresentationStage.DRAW)
            return true
        }

        // Actual attached/visible bind only. Prefetched holders do not consume it.
        if (observe(PresentationStage.BIND) && ValueAnimator.areAnimatorsEnabled()) {
            // First content is immediately legible; a short subtle transition
            // changes opacity only, never delays text or animates list layout.
            view.alpha = 0.85f
            view.animate().alpha(1f).setDuration(120L).start()
        }
        if (!presentationObservations.reported(row.key, kind, PresentationStage.DRAW)) {
            setDrawCallback {
                // This callback is installed only at actual View draw traversal;
                // it is not a pre-draw signal or proof of compositor display.
                if (observe(PresentationStage.DRAW)) setDrawCallback(null)
            }
        }
    }

    private fun bindSources(
        holder: AssistantHolder,
        answer: AnswerRenderWindow,
        key: MessageHolderKey,
        ticket: MessageHolderBinding.Ticket,
        context: Context,
    ) {
        val sources = answer.sources
        holder.sourcesList.movementMethod = null
        if (sources.isEmpty()) {
            holder.sources.visibility = View.GONE
            holder.sourcesHeader.contentDescription = null
            holder.sourcesHeader.setOnClickListener(null)
            holder.sourcesChevron.rotation = 0f
            holder.sourcesLabel.text = ""
            holder.sourcesList.visibility = View.GONE
            holder.sourcesList.text = ""
            return
        }
        val expanded = isSourcesExpanded(key)
        holder.sources.visibility = View.VISIBLE
        holder.sourcesLabel.text = answer.report?.let { report ->
            report.candidates?.let {
                context.getString(R.string.chat_search_stats, it.toString(), sources.size, report.excerpts, report.elapsedMs)
            } ?: context.getString(R.string.chat_search_kept, sources.size, report.excerpts, report.elapsedMs)
        } ?: context.getString(R.string.chat_sources_title, sources.size)
        holder.sourcesHeader.contentDescription = context.getString(
            if (expanded) R.string.chat_sources_collapse else R.string.chat_sources_expand,
        )
        holder.sourcesChevron.rotation = if (expanded) 180f else 0f
        holder.sourcesList.text = if (expanded) SearchSourceLinks.render(context, answer) {
            isCurrentAction(holder, holder.binding, ticket)
        } else ""
        if (expanded) holder.sourcesList.movementMethod = LinkMovementMethod.getInstance()
        holder.sourcesList.visibility = if (expanded) View.VISIBLE else View.GONE
        holder.sourcesHeader.setOnClickListener(ownedAction(holder, holder.binding, ticket) {
            toggleSources(key)
        })
    }

    private fun isSourcesExpanded(key: MessageHolderKey): Boolean = sourceChoices[key] == true

    private fun toggleSources(key: MessageHolderKey) {
        val index = rows.indexOfFirst { it.key == key }
        if (index < 0) return
        val expanded = isSourcesExpanded(key)
        synchronized(sourceChoices) {
            if (sourceChoices.size > MAX_SOURCE_CHOICES) sourceChoices.clear()
            sourceChoices[key] = !expanded
        }
        notifyItemChanged(index)
    }

    private fun isReasoningExpanded(row: ChatRow): Boolean {
        return ReasoningDisclosureRules.expanded(reasoningChoices[row.key], row.streaming, row.message.content)
    }

    private fun toggleReasoning(key: MessageHolderKey) {
        val index = rows.indexOfFirst { it.key == key }
        if (index < 0) return
        val expanded = isReasoningExpanded(rows[index])
        synchronized(reasoningChoices) {
            if (reasoningChoices.size > MAX_REASONING_CHOICES) reasoningChoices.clear()
            reasoningChoices[key] = !expanded
        }
        notifyItemChanged(index)
    }

    // ---------------------------------------------------------------------------------
    // Shared pieces
    // ---------------------------------------------------------------------------------

    /** Returns the status text and whether it should be shown in the danger color. */
    private fun statusOf(context: Context, message: MessageNode): Pair<CharSequence, Boolean>? {
        val text: CharSequence
        val danger: Boolean
        when (message.status) {
            MessageStatus.COMPLETED -> return null
            MessageStatus.PENDING -> {
                text = context.getString(R.string.chat_status_pending)
                danger = false
            }
            // Streaming is already signalled by the typing dots / reasoning line.
            MessageStatus.STREAMING -> return null
            MessageStatus.CANCELLED -> {
                text = context.getString(R.string.chat_status_cancelled)
                danger = false
            }
            MessageStatus.INTERRUPTED -> {
                val label = context.getString(R.string.chat_status_interrupted)
                val info = message.errorInfo?.trim().orEmpty()
                text = if (info.isEmpty()) label else {
                    context.getString(R.string.chat_error_with_detail, label, info)
                }
                danger = false
            }
            MessageStatus.FAILED -> {
                val info = message.errorInfo?.trim()
                text = if (!info.isNullOrEmpty()) info else context.getString(R.string.chat_status_failed)
                danger = true
            }
        }
        val partial = message.role == Role.ASSISTANT && ReasoningDisclosureRules.terminalPartial(
            message.status, message.content, message.reasoningContent,
        )
        return (if (partial) context.getString(R.string.chat_status_with_partial, text) else text) to danger
    }

    private fun bindStatus(holder: AssistantHolder, context: Context, message: MessageNode) {
        val status = statusOf(context, message)
        if (status == null) {
            holder.status.text = ""
            holder.status.visibility = View.GONE
        } else {
            holder.status.text = status.first
            holder.status.setTextColor(
                ContextCompat.getColor(context, if (status.second) R.color.lc_danger else R.color.lc_text_secondary),
            )
            holder.status.visibility = View.VISIBLE
        }
    }

    private fun clearBranchBar(
        container: LinearLayout,
        previous: ImageButton,
        position: TextView,
        next: ImageButton,
    ) {
        container.visibility = View.GONE
        position.text = ""
        previous.setOnClickListener(null)
        next.setOnClickListener(null)
        previous.isEnabled = false
        next.isEnabled = false
    }

    private fun bindBranchBar(
        target: ChatTarget?,
        messageId: String,
        branch: BranchInfo?,
        container: LinearLayout,
        previous: ImageButton,
        position: TextView,
        next: ImageButton,
        enabled: Boolean,
        ownerGuard: () -> Boolean,
    ) {
        if (branch == null || !branch.hasBranches) {
            clearBranchBar(container, previous, position, next)
            return
        }
        container.visibility = View.VISIBLE
        position.text = container.context.getString(R.string.chat_branch_position, branch.position, branch.total)

        val previousId = branch.previousId
        val nextId = branch.nextId

        previous.isEnabled = enabled && previousId != null
        previous.alpha = if (previous.isEnabled) 1f else 0.35f
        previous.setOnClickListener(
            if (enabled && previousId != null) View.OnClickListener {
                if (ownerGuard()) callbacks.onBranchClicked(target, messageId, previousId)
            } else null,
        )

        next.isEnabled = enabled && nextId != null
        next.alpha = if (next.isEnabled) 1f else 0.35f
        next.setOnClickListener(
            if (enabled && nextId != null) View.OnClickListener {
                if (ownerGuard()) callbacks.onBranchClicked(target, messageId, nextId)
            } else null,
        )
    }

    private class UserHolder(view: View) : RecyclerView.ViewHolder(view) {
        val binding = MessageHolderBinding()
        val text: TextView = view.findViewById(R.id.chat_user_text)
        val images = SentImageStrip(view)
        val status: TextView = view.findViewById(R.id.chat_user_status)
        val actions: View = view.findViewById(R.id.chat_user_actions)
        val copy: ImageButton = view.findViewById(R.id.chat_user_copy)
        val edit: ImageButton = view.findViewById(R.id.chat_user_edit)
        val branch: LinearLayout = view.findViewById(R.id.chat_user_branch)
        val branchPrev: ImageButton = view.findViewById(R.id.chat_user_branch_prev)
        val branchPosition: TextView = view.findViewById(R.id.chat_user_branch_position)
        val branchNext: ImageButton = view.findViewById(R.id.chat_user_branch_next)
    }

    private class AssistantHolder(view: View) : RecyclerView.ViewHolder(view) {
        val binding = MessageHolderBinding()
        var presentationRevision: Any? = null
        val reasoningHeader: View = view.findViewById(R.id.chat_reasoning_header)
        val reasoningChevron: View = view.findViewById(R.id.chat_reasoning_chevron)
        val reasoningLabel: ShimmerTextView = view.findViewById(R.id.chat_reasoning_label)
        val thinkingDots: ThinkingOrbitDotsView = view.findViewById(R.id.chat_reasoning_thinking_dots)
        val reasoningText: ChatReasoningTextView = view.findViewById(R.id.chat_reasoning_text)
        val reasoningPreview = ReasoningPreviewSession()
        val reasoningNotice: TextView = view.findViewById(R.id.chat_reasoning_preview_notice)
        val reasoningFull: TextView = view.findViewById(R.id.chat_reasoning_full)
        val body: MarkdownView = view.findViewById(R.id.chat_assistant_body)
        val answerRender = AnswerRenderSession()
        val answerNotice: TextView = view.findViewById(R.id.chat_answer_preview_notice)
        val answerFull: TextView = view.findViewById(R.id.chat_answer_full)
        val sources: View = view.findViewById(R.id.chat_assistant_sources)
        val sourcesHeader: View = view.findViewById(R.id.chat_assistant_sources_header)
        val sourcesChevron: View = view.findViewById(R.id.chat_assistant_sources_chevron)
        val sourcesLabel: TextView = view.findViewById(R.id.chat_assistant_sources_label)
        val sourcesList: TextView = view.findViewById(R.id.chat_assistant_sources_list)
        val status: TextView = view.findViewById(R.id.chat_assistant_status)
        val waitingPill: View = view.findViewById(R.id.chat_assistant_waiting_pill)
        val waitingLabel: TextView = view.findViewById(R.id.chat_assistant_waiting_label)
        val usage: TextView = view.findViewById(R.id.chat_assistant_usage)
        val usageToggle: ImageButton = view.findViewById(R.id.chat_assistant_details_toggle)
        val actions: View = view.findViewById(R.id.chat_assistant_actions)
        val copy: ImageButton = view.findViewById(R.id.chat_assistant_copy)
        val regenerate: ImageButton = view.findViewById(R.id.chat_assistant_regenerate)
        val retry: ImageButton = view.findViewById(R.id.chat_assistant_retry)
        val branch: LinearLayout = view.findViewById(R.id.chat_assistant_branch)
        val branchPrev: ImageButton = view.findViewById(R.id.chat_assistant_branch_prev)
        val branchPosition: TextView = view.findViewById(R.id.chat_assistant_branch_position)
        val branchNext: ImageButton = view.findViewById(R.id.chat_assistant_branch_next)
    }

    private companion object {
        const val TYPE_USER = 0
        const val TYPE_ASSISTANT = 1
        const val MAX_REASONING_CHOICES = 200
        const val MAX_SOURCE_CHOICES = 200
    }
}
