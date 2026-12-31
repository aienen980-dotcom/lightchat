package com.lightchat.app.domain

import com.lightchat.app.network.WireMessage

/**
 * Input for one chat completion request, built from a conversation path by
 * [ContextBudget].
 *
 * @property messages wire messages in root-to-leaf (oldest-to-newest) order.
 *   Roles are the OpenAI-compatible strings `"user"` and `"assistant"`. v0.1
 *   has no system prompt.
 * @property droppedCount how many otherwise eligible history messages were
 *   omitted so the request fits the input budget. Messages skipped because of
 *   their status (failed, cancelled, interrupted, streaming, ...) or blank
 *   content are not counted here.
 * @property keptMessageIds ids of the [MessageNode]s represented in [messages],
 *   in the same order. Callers use this to load attachment bytes only for
 *   messages that actually made it into the request.
 */
data class ChatContext(
    val messages: List<WireMessage>,
    val droppedCount: Int,
    val keptMessageIds: List<String> = emptyList(),
    /** Heuristic tokens of [messages] plus [droppedSummary] (client estimate). */
    val estimatedTokens: Int = 0,
    /** Input budget left after [estimatedTokens]; never negative. */
    val remainingTokens: Int = 0,
    /**
     * Extractive, per-message-truncated digest of dropped history, used only
     * when messages had to be omitted. It is not an LLM-written summary.
     */
    val droppedSummary: String? = null,
    val droppedSummaryTokens: Int = 0,
)
