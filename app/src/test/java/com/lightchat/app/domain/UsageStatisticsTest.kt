package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsageStatisticsTest {
    private fun node(
        id: String,
        role: Role = Role.ASSISTANT,
        status: MessageStatus = MessageStatus.COMPLETED,
        modelId: String? = "deepseek-v4",
        usage: TokenUsage? = null,
    ) = MessageNode(
        id = id,
        conversationId = "c1",
        parentId = null,
        role = role,
        content = "answer",
        modelId = modelId,
        status = status,
        usage = usage,
    )

    @Test fun `empty input produces zero stats`() {
        val stats = UsageStatistics.aggregate(emptyList())
        assertEquals(0, stats.requests)
        assertEquals(0L, stats.promptTokens)
        assertEquals(0L, stats.totalTokens)
        assertEquals(0, stats.ttftSamples)
        assertEquals(emptyList<ModelUsage>(), stats.models)
        assertNull(stats.averageTtftMs)
        assertNull(stats.cacheHitPercent)
    }

    @Test fun `aggregates completed assistant usage and ignores other messages`() {
        val stats = UsageStatistics.aggregate(
            listOf(
                node(
                    "a1",
                    modelId = "model-a",
                    usage = TokenUsage(
                        promptTokens = 100,
                        completionTokens = 20,
                        totalTokens = 120,
                        reasoningTokens = 5,
                        cachedTokens = 40,
                        protocol = "OPENAI_CHAT_COMPLETIONS",
                        firstSseMs = 300,
                        firstTokenMs = 500,
                        renderLatencyMs = 100,
                    ),
                ),
                node(
                    "a2",
                    modelId = "model-b",
                    usage = TokenUsage(
                        promptTokens = 50,
                        completionTokens = 10,
                        estimatedPromptTokens = 999,
                        firstTokenMs = 1500,
                    ),
                ),
                node("u1", role = Role.USER, usage = TokenUsage(promptTokens = 999)),
                node("a3", status = MessageStatus.FAILED, usage = TokenUsage(promptTokens = 999)),
                node("a4", modelId = null, usage = TokenUsage(promptTokens = 3, estimatedPromptTokens = 4)),
                node("a5", modelId = null, usage = TokenUsage(estimatedPromptTokens = 4)),
            ),
        )

        assertEquals(4, stats.requests)
        assertEquals(3, stats.providerReportedRequests)
        assertEquals(1, stats.estimatedOnlyRequests)
        assertEquals(153L, stats.promptTokens)
        assertEquals(4L, stats.estimatedPromptTokens)
        assertEquals(30L, stats.completionTokens)
        assertEquals(5L, stats.reasoningTokens)
        assertEquals(120L + 60L + 3L, stats.totalTokens)
        assertEquals(40L, stats.cachedTokens)
        assertEquals(100L, stats.cacheDenominatorTokens)
        assertEquals(40.0, stats.cacheHitPercent ?: -1.0, 0.0001)
        assertEquals(1000L, stats.averageTtftMs)
        assertEquals(1500L, stats.ttftMaxMs)
        assertEquals(300L, stats.averageFirstByteMs)
        assertEquals(100L, stats.averageRenderMs)
        assertEquals(2, stats.ttftSamples)
        assertEquals(1, stats.renderSamples)
        assertEquals(listOf("model-a", "model-b", UsageStatistics.UNKNOWN_MODEL), stats.models.map { it.model })
        assertEquals(2, stats.models.first { it.model == UsageStatistics.UNKNOWN_MODEL }.requests)
    }

    @Test fun `cache hit uses prompt plus cached for anthropic but prompt for others`() {
        val anthropic = UsageStatistics.aggregate(
            listOf(
                node(
                    "a1",
                    usage = TokenUsage(
                        promptTokens = 100,
                        cachedTokens = 100,
                        protocol = "ANTHROPIC_MESSAGES",
                    ),
                ),
            ),
        )
        assertEquals(200L, anthropic.cacheDenominatorTokens)
        assertEquals(50.0, anthropic.cacheHitPercent ?: -1.0, 0.0001)

        val openai = UsageStatistics.aggregate(
            listOf(
                node(
                    "a2",
                    usage = TokenUsage(
                        promptTokens = 100,
                        cachedTokens = 100,
                        protocol = "OPENAI_CHAT_COMPLETIONS",
                    ),
                ),
            ),
        )
        assertEquals(100L, openai.cacheDenominatorTokens)
        assertEquals(100.0, openai.cacheHitPercent ?: -1.0, 0.0001)
    }

    @Test fun `unknown cache reports do not turn into zero percent`() {
        val s = UsageStatistics.aggregate(listOf(
            node("a", usage = TokenUsage(promptTokens = 100)),
            node("b", usage = TokenUsage(promptTokens = 200, estimatedPromptTokens = 800)),
        ))
        assertEquals(0L, s.cacheDenominatorTokens)
        assertNull(s.cacheHitPercent)
    }

    @Test fun `cache percent excludes unmatched prompt and cache counters`() {
        val s = UsageStatistics.aggregate(listOf(
            node("paired", usage = TokenUsage(promptTokens = 100, cachedTokens = 40,
                protocol = "OPENAI_CHAT_COMPLETIONS")),
            node("missing-cache", usage = TokenUsage(promptTokens = 900)),
            node("missing-prompt", usage = TokenUsage(cachedTokens = 70)),
            node("measured-zero", usage = TokenUsage(promptTokens = 80, cachedTokens = 0)),
        ))
        assertEquals(110L, s.cachedTokens)
        assertEquals(40L, s.cacheNumeratorTokens)
        assertEquals(180L, s.cacheDenominatorTokens)
        assertEquals(40.0 * 100.0 / 180.0, s.cacheHitPercent ?: -1.0, 0.0001)
    }

    @Test fun `reported zero cache is a measured zero not unknown`() {
        val s = UsageStatistics.aggregate(listOf(
            node("a", usage = TokenUsage(promptTokens = 100, cachedTokens = 0)),
            node("b", usage = TokenUsage(promptTokens = 1000)),
        ))
        assertEquals(100L, s.cacheDenominatorTokens)
        assertEquals(0.0, s.cacheHitPercent ?: -1.0, 0.0001)
    }

    @Test fun `cache comparisons exclude malformed and non-comparable reports`() {
        val s = UsageStatistics.aggregate(listOf(
            node("anthropic", usage = TokenUsage(promptTokens = 0, cachedTokens = 100,
                protocol = "ANTHROPIC_MESSAGES")),
            node("inclusive", usage = TokenUsage(promptTokens = 100, cachedTokens = 50,
                protocol = "OPENAI_RESPONSES")),
            node("negative-cache", usage = TokenUsage(promptTokens = 300, cachedTokens = -1)),
            node("negative-prompt", usage = TokenUsage(promptTokens = -1, cachedTokens = 999)),
            node("impossible", usage = TokenUsage(promptTokens = 100, cachedTokens = 101,
                protocol = "OPENAI_CHAT_COMPLETIONS")),
            node("empty", usage = TokenUsage(promptTokens = 0, cachedTokens = 0)),
        ))
        assertEquals(200L, s.cacheDenominatorTokens)
        assertEquals(75.0, s.cacheHitPercent ?: -1.0, 0.0001)
    }

    @Test fun `models are ordered by total then requests then name`() {
        val stats = UsageStatistics.aggregate(
            listOf(
                node("a1", modelId = "z", usage = TokenUsage(promptTokens = 10, completionTokens = 0)),
                node("a2", modelId = "b", usage = TokenUsage(promptTokens = 20, completionTokens = 0)),
                node("a3", modelId = "a", usage = TokenUsage(promptTokens = 10, completionTokens = 0)),
            ),
        )
        assertEquals(listOf("b", "a", "z"), stats.models.map { it.model })
    }
}
