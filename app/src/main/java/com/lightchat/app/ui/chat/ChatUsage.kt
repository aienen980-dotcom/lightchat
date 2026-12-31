package com.lightchat.app.ui.chat

import com.lightchat.app.domain.AttachmentContextMetrics
import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage
import java.text.NumberFormat
import java.util.Locale

/**
 * Normalized token counters. Missing fields stay at [promptTokens] =
 * [completionTokens] = [reasoningTokens] = 0, while the `has*` flags remember
 * whether the provider actually reported that field (null is unknown, 0 is a
 * reported zero). [totalTokens] always carries a usable total: the provider's
 * value when positive, else prompt + completion.
 */
data class TokenUsageTotals(
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val hasPrompt: Boolean = false,
    val hasCompletion: Boolean = false,
    val hasReasoning: Boolean = false,
) {
    val hasAny: Boolean
        get() = promptTokens > 0L || completionTokens > 0L ||
            reasoningTokens > 0L || totalTokens > 0L
}

/**
 * Context usage for the active branch: tokens used by the next request (or the
 * prompt size of the last reply) against the selected model's window.
 *
 * [estimated] is true when the number comes from [ContextBudget]'s heuristic
 * instead of the provider's reported prompt tokens. [defaultLimit] is true when
 * the model has no positive `contextWindow` and the built-in default is used.
 */
data class ContextUsage(
    val usedTokens: Int,
    val limitTokens: Int,
    val estimated: Boolean,
    val defaultLimit: Boolean,
    val lastReportedPromptTokens: Int? = null,
    val requestedInputLimit: Int? = null,
    val providerTotalLimit: Int? = null,
    val providerInputLimit: Int? = null,
    val reservedOutputTokens: Int? = null,
    val budgetProblem: String? = null,
    val nextBudgetPresentation: Boolean = false,
)

/** A normalized usage field to render, in display order. */
internal enum class UsageField { INPUT, OUTPUT, REASONING, TOTAL }

/** Pure token arithmetic and context accounting; no Android dependencies. */
internal object ChatUsageMath {

    /**
     * Fields to display for [totals]: reported input/output, reasoning only
     * when positive, and the total whenever there is any usage to show.
     */
    fun fields(totals: TokenUsageTotals): List<UsageField> {
        val fields = ArrayList<UsageField>(4)
        if (totals.hasPrompt) fields.add(UsageField.INPUT)
        if (totals.hasCompletion) fields.add(UsageField.OUTPUT)
        if (totals.hasReasoning && totals.reasoningTokens > 0L) fields.add(UsageField.REASONING)
        if (totals.hasAny) fields.add(UsageField.TOTAL)
        return fields
    }

    /**
     * Normalizes one provider usage object. Returns null when the provider gave
     * no usable numbers (all fields null or zero).
     */
    fun normalize(usage: TokenUsage?): TokenUsageTotals? {
        if (usage == null) return null
        val prompt = usage.promptTokens?.coerceAtLeast(0)?.toLong()
        val completion = usage.completionTokens?.coerceAtLeast(0)?.toLong()
        val reasoning = usage.reasoningTokens?.coerceAtLeast(0)?.toLong()
        val reportedTotal = usage.totalTokens?.takeIf { it > 0 }?.toLong() ?: 0L
        val total = if (reportedTotal > 0L) {
            reportedTotal
        } else {
            (prompt ?: 0L) + (completion ?: 0L)
        }
        val totals = TokenUsageTotals(
            promptTokens = prompt ?: 0L,
            completionTokens = completion ?: 0L,
            reasoningTokens = reasoning ?: 0L,
            totalTokens = total,
            hasPrompt = prompt != null,
            hasCompletion = completion != null,
            hasReasoning = reasoning != null,
        )
        return if (totals.hasAny) totals else null
    }

    /** Adds two normalized totals; null acts as zero. */
    fun add(a: TokenUsageTotals?, b: TokenUsageTotals?): TokenUsageTotals? {
        if (a == null) return b
        if (b == null) return a
        return TokenUsageTotals(
            promptTokens = a.promptTokens + b.promptTokens,
            completionTokens = a.completionTokens + b.completionTokens,
            reasoningTokens = a.reasoningTokens + b.reasoningTokens,
            totalTokens = a.totalTokens + b.totalTokens,
            hasPrompt = a.hasPrompt || b.hasPrompt,
            hasCompletion = a.hasCompletion || b.hasCompletion,
            hasReasoning = a.hasReasoning || b.hasReasoning,
        )
    }

    /** Sums every usable usage object in [usages]. */
    fun sum(usages: Iterable<TokenUsage?>): TokenUsageTotals? {
        var totals: TokenUsageTotals? = null
        for (usage in usages) totals = add(totals, normalize(usage))
        return totals
    }

    /**
     * Sums usage across all supplied messages (all branches of a conversation),
     * ignoring messages that have no usable usage. Null when nothing was metered.
     */
    fun sumMessages(messages: List<MessageNode>): TokenUsageTotals? {
        var totals: TokenUsageTotals? = null
        for (message in messages) totals = add(totals, normalize(message.usage))
        return totals
    }

    /** Locale-aware grouped integer formatting (3,120 in en-US, 3.120 in de-DE). */
    fun formatNumber(value: Long, locale: Locale = Locale.getDefault()): String =
        NumberFormat.getIntegerInstance(locale).format(value)

    /**
     * Share of prompt tokens served from the provider cache, 0..100, or null when
     * the provider did not report cached tokens or the denominator is unknown.
     * Anthropic reports cache reads separately from input tokens; the other
     * protocols include cached tokens in the prompt count.
     */
    fun cacheHitPercent(usage: TokenUsage?): Double? {
        if (usage == null) return null
        val cached = usage.cachedTokens?.coerceAtLeast(0) ?: return null
        val prompt = usage.promptTokens?.coerceAtLeast(0) ?: return null
        val denominator = if (usage.protocol == "ANTHROPIC_MESSAGES") prompt + cached else prompt
        if (denominator <= 0) return null
        return (cached.toDouble() * 100.0 / denominator).coerceIn(0.0, 100.0)
    }

    /**
     * Relative difference between the client's pre-request estimate and the
     * provider's reported prompt tokens, in percent. Positive means the client
     * underestimated. Null when either side is missing or the actual count is 0.
     */
    fun promptDeltaPercent(usage: TokenUsage?): Double? {
        if (usage == null) return null
        val actual = usage.promptTokens?.takeIf { it > 0 } ?: return null
        val estimated = usage.estimatedPromptTokens ?: return null
        return usage.promptDeltaPercent
            ?: ((estimated - actual).toDouble() * 100.0 / actual)
    }

    /** Model window when declared and positive, otherwise the built-in default. */
    fun contextLimitTokens(model: ModelInfo?): Int {
        val declared = model?.contextWindow
        return if (declared != null && declared > 0) declared else ContextBudget.DEFAULT_MAX_INPUT_TOKENS
    }

    /** True when [model] does not declare a positive context window. */
    fun usesDefaultContextLimit(model: ModelInfo?): Boolean {
        val declared = model?.contextWindow
        return declared == null || declared <= 0
    }

    /**
     * Estimates the input tokens of the request built from [path].
     *
     * Eligibility and turn trimming come from [ContextBudget.buildContext]
     * (run with an effectively unlimited budget so the estimate can exceed the
     * displayed window instead of silently saturating at it). Each eligible
     * message contributes its content estimate plus
     * [ContextBudget.IMAGE_TOKEN_ESTIMATE] per image: image counts default to
     * the user message's persisted attachment ids and can be overridden through
     * [imageCountByMessageId].
     */
    fun estimateContextTokens(
        path: List<MessageNode>,
        imageCountByMessageId: Map<String, Int> = emptyMap(),
        maxMessages: Int? = null,
        attachmentMetrics: AttachmentContextMetrics = AttachmentContextMetrics.Empty,
    ): Int {
        if (path.isEmpty()) return 0
        val knownAttachments = attachmentMetrics.attachmentMessageIds
        val counts = HashMap<String, Int>()
        for (node in path) {
            if (node.role == Role.USER && node.attachmentIds.isNotEmpty()) {
                if (node.id in knownAttachments) {
                    // Real attachment rows were inspected: documents must not
                    // be charged as images, and a document whose text file is
                    // unavailable contributes nothing (matching the builder).
                    val images = attachmentMetrics.imageCountByMessageId[node.id] ?: 0
                    if (images > 0) counts[node.id] = images else counts.remove(node.id)
                } else {
                    // Legacy path: attachment metadata is unknown, keep the
                    // conservative one-image-per-attachment fallback.
                    counts[node.id] = node.attachmentIds.size
                }
            }
        }
        for ((id, count) in imageCountByMessageId) {
            if (count > 0) counts[id] = count else counts.remove(id)
        }
        val built = ContextBudget.buildContext(
            path = path,
            maxInputTokens = Int.MAX_VALUE,
            imageCountByMessageId = counts,
            documentCountByMessageId = attachmentMetrics.documentCountByMessageId,
            documentTokenEstimatesByMessageId = attachmentMetrics.documentTokenEstimatesByMessageId,
            maxMessages = maxMessages,
        )
        return (built.estimatedTokens - built.droppedSummaryTokens)
            .coerceIn(0, Int.MAX_VALUE)
    }
}

/**
 * Memoizes the usage scans that feed the chat screen.
 *
 * Session totals only walk the persisted store when its list instance changes
 * (send, completion, edit, branch structure changes), not on every streaming
 * tick. The context estimate is cached by the message store identity plus the
 * active leaf, so streaming content/reasoning updates reuse the same number;
 * the provider's reported prompt tokens still win as soon as a usage event
 * arrives because that path is checked before the cache.
 */
internal class ChatUsageTracker {

    private var sessionSource: List<MessageNode>? = null
    private var sessionTotals: TokenUsageTotals? = null
    private var sessionUsageById: Map<String, TokenUsage> = emptyMap()

    private var estimateSource: List<MessageNode>? = null
    private var estimateLeaf: String? = null
    private var estimateMaxMessages: Int? = null
    private var estimateMetrics: AttachmentContextMetrics? = null
    private var estimateTokens: Int = 0
    private var estimateReportedPromptTokens: Int? = null

    /**
     * @param displayPath active path as rendered (may include the live
     *   streaming message carrying the latest usage event).
     * @param estimatePath active path from persisted nodes, used only when no
     *   reported prompt tokens are available.
     */
    fun contextUsage(
        displayPath: List<MessageNode>,
        estimatePath: List<MessageNode>,
        allMessages: List<MessageNode>,
        activeLeafId: String?,
        model: ModelInfo?,
        maxMessages: Int? = null,
        attachmentMetrics: AttachmentContextMetrics = AttachmentContextMetrics.Empty,
        nextBudget: ContextBudgetPresentation? = null,
    ): ContextUsage {
        val limit = nextBudget?.limitTokens ?: ChatUsageMath.contextLimitTokens(model)
        val defaultLimit = nextBudget?.defaultLimit ?: ChatUsageMath.usesDefaultContextLimit(model)
        val last = displayPath.lastOrNull()
        val reportedPrompt = last
            ?.takeIf { it.role == Role.ASSISTANT }
            ?.usage
            ?.promptTokens
            ?.takeIf { it > 0 }
        if (nextBudget == null && reportedPrompt != null) {
            return ContextUsage(
                usedTokens = reportedPrompt,
                limitTokens = limit,
                estimated = false,
                defaultLimit = defaultLimit,
            )
        }
        val estimate = if (estimateSource === allMessages &&
            estimateLeaf == activeLeafId &&
            estimateMaxMessages == maxMessages &&
            estimateMetrics == attachmentMetrics
        ) {
            estimateTokens
        } else {
            val computed = ChatUsageMath.estimateContextTokens(
                estimatePath,
                maxMessages = maxMessages,
                attachmentMetrics = attachmentMetrics,
            )
            estimateSource = allMessages
            estimateLeaf = activeLeafId
            estimateMaxMessages = maxMessages
            estimateMetrics = attachmentMetrics
            estimateReportedPromptTokens = estimatePath.lastOrNull {
                it.role == Role.ASSISTANT && it.status != MessageStatus.PENDING && it.status != MessageStatus.STREAMING
            }?.usage?.promptTokens?.takeIf { it >= 0 }
            estimateTokens = computed
            computed
        }
        return ContextUsage(
            usedTokens = estimate,
            limitTokens = limit,
            estimated = true,
            defaultLimit = defaultLimit,
            lastReportedPromptTokens = if (nextBudget != null) estimateReportedPromptTokens else null,
            requestedInputLimit = nextBudget?.requestedInputLimit,
            providerTotalLimit = nextBudget?.providerTotalLimit,
            providerInputLimit = nextBudget?.providerInputLimit,
            reservedOutputTokens = nextBudget?.reservedOutputTokens,
            budgetProblem = nextBudget?.budgetProblem,
            nextBudgetPresentation = nextBudget != null,
        )
    }

    /**
     * Cumulative usage across every message in the conversation (all branches),
     * plus the in-flight assistant's usage event before it is persisted.
     */
    fun sessionUsage(allMessages: List<MessageNode>, live: MessageNode? = null): TokenUsageTotals? {
        if (sessionSource !== allMessages) {
            var totals: TokenUsageTotals? = null
            val byId = HashMap<String, TokenUsage>(allMessages.size * 2)
            for (message in allMessages) {
                totals = ChatUsageMath.add(totals, ChatUsageMath.normalize(message.usage))
                message.usage?.let { byId[message.id] = it }
            }
            sessionSource = allMessages
            sessionTotals = totals
            sessionUsageById = byId
        }
        val base = sessionTotals
        val liveUsage = live?.usage ?: return base
        // The live row is normally the persisted placeholder with no usage yet;
        // once finishRun has stored the same usage, do not count it twice.
        if (sessionUsageById.containsKey(live.id)) return base
        return ChatUsageMath.add(base, ChatUsageMath.normalize(liveUsage))
    }
}
