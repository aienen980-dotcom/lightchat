package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage

/** Aggregated usage for one stored model id. */
data class ModelUsage(
    val model: String,
    val requests: Int,
    val promptTokens: Long,
    val estimatedPromptTokens: Long,
    val completionTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val cachedTokens: Long,
)

/**
 * All-time totals across saved completed assistant replies, including replies
 * on non-active branches (they were real provider calls). Provider-reported
 * token counts stay separate from client estimates.
 */
data class UsageStatistics(
    val requests: Int,
    val providerReportedRequests: Int,
    val estimatedOnlyRequests: Int,
    val promptTokens: Long,
    val estimatedPromptTokens: Long,
    val completionTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val cachedTokens: Long,
    /** Cached tokens from only the samples included in cacheDenominatorTokens. */
    val cacheNumeratorTokens: Long,
    val cacheDenominatorTokens: Long,
    val ttftSamples: Int,
    val ttftTotalMs: Long,
    val ttftMaxMs: Long,
    val firstByteSamples: Int,
    val firstByteTotalMs: Long,
    val renderSamples: Int,
    val renderTotalMs: Long,
    val models: List<ModelUsage>,
) {
    val averageTtftMs: Long?
        get() = average(ttftTotalMs, ttftSamples)

    val averageFirstByteMs: Long?
        get() = average(firstByteTotalMs, firstByteSamples)

    val averageRenderMs: Long?
        get() = average(renderTotalMs, renderSamples)

    /** Share of prompt tokens served from cache among comparable reports, or null without data. */
    val cacheHitPercent: Double?
        get() {
            if (cacheDenominatorTokens <= 0L) return null
            return (cacheNumeratorTokens.toDouble() * 100.0 / cacheDenominatorTokens)
                .coerceIn(0.0, 100.0)
        }

    companion object {
        const val UNKNOWN_MODEL = "(unknown)"

        fun aggregate(messages: List<MessageNode>): UsageStatistics {
            val totals = UsageAccumulator()
            for (message in messages) {
                if (message.role != Role.ASSISTANT) continue
                if (message.status != MessageStatus.COMPLETED) continue
                val usage = message.usage ?: continue
                totals.add(message.modelId, usage)
            }
            return totals.build()
        }

        private fun average(total: Long, samples: Int): Long? =
            if (samples <= 0) null else total / samples
    }
}

internal class UsageAccumulator {
    private var requests = 0
    private var reported = 0
    private var estimatedOnly = 0
    private var prompt = 0L
    private var estimatedPrompt = 0L
    private var completion = 0L
    private var reasoning = 0L
    private var total = 0L
    private var cached = 0L
    private var cacheNumerator = 0L
    private var cacheDenominator = 0L
    private var ttftSamples = 0
    private var ttftTotal = 0L
    private var ttftMax = 0L
    private var firstByteSamples = 0
    private var firstByteTotal = 0L
    private var renderSamples = 0
    private var renderTotal = 0L
    private val models = LinkedHashMap<String, ModelTotals>()

    fun add(modelId: String?, usage: TokenUsage) {
        val model = modelId?.takeIf { it.isNotBlank() } ?: UsageStatistics.UNKNOWN_MODEL
        val promptTokens = usage.promptTokens?.coerceAtLeast(0)?.toLong()
        val completionTokens = usage.completionTokens?.coerceAtLeast(0)?.toLong() ?: 0L
        val reasoningTokens = usage.reasoningTokens?.coerceAtLeast(0)?.toLong() ?: 0L
        val reportedTotal = usage.totalTokens?.takeIf { it > 0 }?.toLong()
        val totalTokens = reportedTotal ?: (promptTokens ?: 0L) + completionTokens
        val estimated = usage.estimatedPromptTokens?.coerceAtLeast(0)?.toLong()
        val cachedTokens = usage.cachedTokens?.coerceAtLeast(0)?.toLong() ?: 0L

        requests += 1
        if (promptTokens != null) reported += 1
        if (promptTokens == null && estimated != null) estimatedOnly += 1
        prompt += promptTokens ?: 0L
        estimatedPrompt += if (promptTokens == null) estimated ?: 0L else 0L
        completion += completionTokens
        reasoning += reasoningTokens
        total += totalTokens
        cached += cachedTokens
        // Keep the total reported cached count above, but calculate the hit
        // rate only from paired, valid counters. Unknown is not measured zero,
        // and a cached-only report cannot be divided by another request's input.
        val actualPrompt = usage.promptTokens?.takeIf { it >= 0 }?.toLong()
        val actualCached = usage.cachedTokens?.takeIf { it >= 0 }?.toLong()
        if (actualPrompt != null && actualCached != null) {
            // Anthropic reports cache reads separately from input_tokens;
            // OpenAI/Gemini include them in the prompt count.
            val denominator = if (usage.protocol == "ANTHROPIC_MESSAGES") {
                actualPrompt + actualCached
            } else {
                actualPrompt
            }
            // Reject impossible inclusive reports rather than distort the rate.
            if (denominator > 0L && actualCached <= denominator) {
                cacheNumerator += actualCached
                cacheDenominator += denominator
            }
        }

        usage.firstTokenMs?.takeIf { it >= 0 }?.let {
            ttftSamples += 1
            ttftTotal += it
            if (it > ttftMax) ttftMax = it
        }
        usage.firstSseMs?.takeIf { it >= 0 }?.let {
            firstByteSamples += 1
            firstByteTotal += it
        }
        usage.renderLatencyMs?.takeIf { it >= 0 }?.let {
            renderSamples += 1
            renderTotal += it
        }

        val entry = models.getOrPut(model) { ModelTotals(model) }
        entry.requests += 1
        entry.prompt += promptTokens ?: 0L
        entry.estimatedPrompt += if (promptTokens == null) estimated ?: 0L else 0L
        entry.completion += completionTokens
        entry.reasoning += reasoningTokens
        entry.total += totalTokens
        entry.cached += cachedTokens
    }

    fun build(): UsageStatistics = UsageStatistics(
        requests = requests,
        providerReportedRequests = reported,
        estimatedOnlyRequests = estimatedOnly,
        promptTokens = prompt,
        estimatedPromptTokens = estimatedPrompt,
        completionTokens = completion,
        reasoningTokens = reasoning,
        totalTokens = total,
        cachedTokens = cached,
        cacheNumeratorTokens = cacheNumerator,
        cacheDenominatorTokens = cacheDenominator,
        ttftSamples = ttftSamples,
        ttftTotalMs = ttftTotal,
        ttftMaxMs = ttftMax,
        firstByteSamples = firstByteSamples,
        firstByteTotalMs = firstByteTotal,
        renderSamples = renderSamples,
        renderTotalMs = renderTotal,
        models = models.values.map { it.build() }.sortedWith(
            compareByDescending<ModelUsage> { it.totalTokens }
                .thenByDescending { it.requests }
                .thenBy { it.model },
        ),
    )
}

private class ModelTotals(val model: String) {
    var requests = 0
    var prompt = 0L
    var estimatedPrompt = 0L
    var completion = 0L
    var reasoning = 0L
    var total = 0L
    var cached = 0L

    fun build() = ModelUsage(
        model = model,
        requests = requests,
        promptTokens = prompt,
        estimatedPromptTokens = estimatedPrompt,
        completionTokens = completion,
        reasoningTokens = reasoning,
        totalTokens = total,
        cachedTokens = cached,
    )
}
