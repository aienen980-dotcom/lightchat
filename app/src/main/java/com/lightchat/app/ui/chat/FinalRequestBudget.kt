package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.domain.MemoryRetrieval
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.WireMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

internal data class RequestEnvelope(
    val template: ChatRequest,
    val history: List<WireMessage>,
    val prompt: RuntimePromptContext,
    val rankedMemories: List<MemoryItem>,
    val protectedToolTail: List<WireMessage>,
    val maxInputTokens: Int,
)

internal data class TrimStats(
    val removedMemories: Int = 0,
    val removedHistoryMessages: Int = 0,
    val removedDigest: Boolean = false,
)

internal sealed interface FitResult {
    val estimatedInputTokens: Long

    data class Accepted(
        val request: ChatRequest,
        val next: RequestEnvelope,
        override val estimatedInputTokens: Long,
        val counts: TrimStats,
    ) : FitResult

    data class Rejected(
        val error: ChatEvent.Error,
        override val estimatedInputTokens: Long,
        val limit: Int,
    ) : FitResult
}

internal object FinalRequestBudget {
    private const val REPLY_FRAME_TOKENS = 4L
    private const val MESSAGE_FRAME_TOKENS = 4L
    private const val TOOL_FRAME_TOKENS = 8L

    /** Deterministic input estimate, not an exact provider tokenizer or billing count. */
    fun estimateRequestTokens(request: ChatRequest): Long {
        var total = REPLY_FRAME_TOKENS + request.messages.sumOf(::messageCost)
        for (tool in request.tools) {
            total += TOOL_FRAME_TOKENS
            total += ContextBudget.estimateTokens(tool.name)
            total += ContextBudget.estimateTokens(tool.description)
            total += ContextBudget.estimateTokens(tool.parameters.toString())
        }
        if (request.requireToolCall) total += 4
        return total
    }

    private fun messageCost(message: WireMessage): Long {
        var total = MESSAGE_FRAME_TOKENS + ContextBudget.estimateTokens(message.role) +
            ContextBudget.estimateTokens(message.content)
        message.openAiToolReasoning?.let { total += ContextBudget.estimateTokens(it) }
        for (image in message.images) {
            // Media tokenization differs by model; keep the client's image estimate
            // rather than miscounting transport base64 as model-visible text.
            total += ContextBudget.IMAGE_TOKEN_ESTIMATE + 4L +
                ContextBudget.estimateTokens(image.mimeType)
        }
        for (call in message.toolCalls) {
            total += 4L + ContextBudget.estimateTokens(call.id) +
                ContextBudget.estimateTokens(call.name) +
                ContextBudget.estimateTokens(call.arguments)
        }
        message.toolCallId?.let { total += ContextBudget.estimateTokens(it) }
        message.toolName?.let { total += ContextBudget.estimateTokens(it) }
        return total
    }

    /**
     * Fit the actual assembled request. Only optional memory/old complete history
     * is removed. The latest actual user, trusted system messages and current
     * tool exchanges are immutable for this request. Never mutate the caller's lists.
     */
    fun fit(env: RequestEnvelope): FitResult {
        var history = env.history
        val privacy = env.template.memoryPrivacy
        val allowsRead = privacy?.allowsRead() == true
        val allowsSensitive = privacy?.allowsSensitive() == true
        val now = System.currentTimeMillis()
        var memories = if (allowsRead && privacy != null) env.rankedMemories.filter {
            privacy.allowsScope(it) && MemoryRetrieval.isActiveAt(it, now) &&
                MemoryRetrieval.mayExport(it, allowsSensitive)
        } else emptyList()
        var prompt = env.prompt.copy(maxInputTokens = env.maxInputTokens)
        var removedMemories = 0
        var removedHistory = 0
        var removedDigest = false

        fun bounded(value: Long): Int = value.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

        fun assemble(): FitResult.Accepted {
            val selectedHistory = history + env.protectedToolTail
            // The runtime block's local figure is for selected messages + excerpt.
            // Its separate final estimate below includes the actual background,
            // runtime, and tool definitions too.
            val localEstimate = selectedHistory.sumOf(::messageCost) +
                (prompt.droppedSummary?.let(ContextBudget::estimateTokens) ?: 0)
            val metadata = prompt.copy(
                estimatedInputTokens = bounded(localEstimate),
                remainingInputTokens = bounded(env.maxInputTokens.toLong() - localEstimate),
                memoryPrompt = MemoryRetrieval.formatPrompt(memories, prompt.zh, allowSensitive = allowsSensitive),
            )
            // A never-admitted request that contains no memory can proceed
            // without the guard. After any memory-bearing request was actually
            // opened, keep the guard on all subsequent rounds: tool tails may
            // already contain derivative model text from the earlier data.
            val requestGuard = privacy?.takeIf { memories.isNotEmpty() || it.hasAdmitted || it.requiresAdmission }
            val request = RuntimePromptAssembly.attach(
                env.template.copy(messages = selectedHistory, memoryPrivacy = requestGuard), metadata,
            )
            val next = env.copy(history = history, prompt = metadata, rankedMemories = memories)
            return FitResult.Accepted(
                request, next, estimateRequestTokens(request),
                TrimStats(removedMemories, removedHistory, removedDigest),
            )
        }

        val limit = env.maxInputTokens.toLong()
        var candidate = assemble()

        // The retrieval list is ranked from highest to lowest priority. Retain
        // pinned entries until ordinary memory and eligible old history are gone.
        while (candidate.estimatedInputTokens > limit) {
            val index = memories.indexOfLast { !it.pinned }
            if (index < 0) break
            memories = memories.filterIndexed { i, _ -> i != index }
            removedMemories++
            candidate = assemble()
        }
        if (candidate.estimatedInputTokens > limit && !prompt.droppedSummary.isNullOrBlank()) {
            prompt = prompt.copy(droppedSummary = null)
            removedDigest = true
            candidate = assemble()
        }

        while (candidate.estimatedInputTokens > limit) {
            val groups = removableOldTurns(history)
            if (groups.isEmpty()) break
            // Remove enough whole oldest turns to address the excess in a batch.
            // Rebuild and check the full request afterward: changing runtime
            // counts/framing can slightly alter the estimate.
            val excess = candidate.estimatedInputTokens - limit
            val indices = HashSet<Int>()
            var removedCost = 0L
            for (group in groups) {
                for (index in group) {
                    indices.add(index)
                    removedCost += messageCost(history[index])
                }
                if (removedCost >= excess) break
            }
            if (indices.isEmpty()) break
            history = history.filterIndexed { index, _ -> index !in indices }
            removedHistory += indices.size
            prompt = prompt.copy(droppedCount = bounded(prompt.droppedCount.toLong() + indices.size))
            candidate = assemble()
        }

        while (candidate.estimatedInputTokens > limit && memories.isNotEmpty()) {
            memories = memories.dropLast(1)
            removedMemories++
            candidate = assemble()
        }

        return if (candidate.estimatedInputTokens <= limit) candidate else
            FitResult.Rejected(
                error = ChatEvent.Error(
                    kind = ChatErrorKind.CONTEXT_LENGTH,
                    detail = "Estimated request input (${candidate.estimatedInputTokens} tokens) exceeds " +
                        "the available input budget (${env.maxInputTokens} tokens). The latest user message, " +
                        "system instructions, and current tool exchanges were preserved.",
                    retryable = false,
                ),
                estimatedInputTokens = candidate.estimatedInputTokens,
                limit = env.maxInputTokens,
            )
    }

    /** Only a prefix of complete earlier user turns may be removed. */
    private fun removableOldTurns(history: List<WireMessage>): List<List<Int>> {
        fun isUser(index: Int) = history[index].role.trim().equals("user", ignoreCase = true)
        val latest = history.indices.lastOrNull(::isUser) ?: return emptyList()
        var start = history.indices.firstOrNull(::isUser) ?: return emptyList()
        val groups = ArrayList<List<Int>>()
        while (start < latest) {
            var end = start + 1
            while (end < latest && !isUser(end)) end++
            // Genuine system/persona instructions remain even when an adjacent
            // historical turn is removed.
            val group = (start until end).filter { index ->
                !history[index].role.trim().equals("system", ignoreCase = true)
            }
            if (!completeTurn(group.map(history::get))) break
            groups += group
            start = end
        }
        return groups
    }

    /**
     * Do not split malformed/cross-turn tool pairs. Tool IDs may repeat in
     * independent turns; completeness is evaluated within this whole unit.
     */
    private fun completeTurn(messages: List<WireMessage>): Boolean {
        val pending = HashMap<String, Int>()
        for (message in messages) {
            when (message.role.trim().lowercase()) {
                "user" -> if (message.toolCalls.isNotEmpty() || message.toolCallId != null) return false
                "assistant" -> {
                    if (message.toolCallId != null) return false
                    for (call in message.toolCalls) {
                        if (call.id.isBlank()) return false
                        pending[call.id] = (pending[call.id] ?: 0) + 1
                    }
                }
                "tool" -> {
                    if (message.toolCalls.isNotEmpty()) return false
                    val id = message.toolCallId?.takeIf { it.isNotBlank() } ?: return false
                    val count = pending[id] ?: return false
                    if (count == 1) pending.remove(id) else pending[id] = count - 1
                }
                else -> return false
            }
        }
        return pending.isEmpty()
    }

    /** The only branch that invokes the network opener is the accepted one. */
    fun streamIfFit(fit: FitResult, open: (ChatRequest) -> Flow<ChatEvent>): Flow<ChatEvent> =
        when (fit) {
            is FitResult.Accepted -> open(fit.request)
            is FitResult.Rejected -> flowOf(fit.error)
        }
}
