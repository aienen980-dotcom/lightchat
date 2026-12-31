package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.domain.AttachmentContextMetrics
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUsageMathTest {

    private fun node(
        id: String,
        role: Role,
        status: MessageStatus = MessageStatus.COMPLETED,
        content: String = "abcd",
        attachmentIds: List<String> = emptyList(),
        usage: TokenUsage? = null,
        reasoning: String? = null,
    ) = MessageNode(
        id = id,
        conversationId = "c1",
        parentId = null,
        role = role,
        content = content,
        reasoningContent = reasoning,
        status = status,
        usage = usage,
        attachmentIds = attachmentIds,
    )

    @Test fun `normalize returns null for missing or all-zero usage`() {
        assertNull(ChatUsageMath.normalize(null))
        assertNull(ChatUsageMath.normalize(TokenUsage()))
        assertNull(ChatUsageMath.normalize(TokenUsage(promptTokens = 0, completionTokens = 0, totalTokens = 0)))
    }

    @Test fun `normalize keeps reported zero fields and derives missing total`() {
        val totals = ChatUsageMath.normalize(TokenUsage(promptTokens = 120, completionTokens = 45))
        assertEquals(TokenUsageTotals(
            promptTokens = 120,
            completionTokens = 45,
            reasoningTokens = 0,
            totalTokens = 165,
            hasPrompt = true,
            hasCompletion = true,
            hasReasoning = false,
        ), totals)
        assertEquals(
            listOf(UsageField.INPUT, UsageField.OUTPUT, UsageField.TOTAL),
            ChatUsageMath.fields(totals!!),
        )
    }

    @Test fun `normalize prefers provider total and only lists positive reasoning`() {
        val totals = ChatUsageMath.normalize(
            TokenUsage(promptTokens = 120, completionTokens = 45, totalTokens = 200, reasoningTokens = 30),
        )
        assertEquals(200, totals!!.totalTokens)
        assertEquals(30, totals.reasoningTokens)
        assertTrue(totals.hasReasoning)
        assertTrue(UsageField.REASONING in ChatUsageMath.fields(totals))

        val zeroReasoning = ChatUsageMath.normalize(
            TokenUsage(promptTokens = 10, completionTokens = 5, reasoningTokens = 0),
        )!!
        assertFalse(UsageField.REASONING in ChatUsageMath.fields(zeroReasoning))
    }

    @Test fun `normalize handles partial fields and sums across usages`() {
        val inputOnly = ChatUsageMath.normalize(TokenUsage(promptTokens = 100))!!
        assertEquals(100, inputOnly.totalTokens)
        assertEquals(listOf(UsageField.INPUT, UsageField.TOTAL), ChatUsageMath.fields(inputOnly))

        val summed = ChatUsageMath.sum(
            listOf(
                TokenUsage(promptTokens = 100, completionTokens = 20),
                null,
                TokenUsage(completionTokens = 30, reasoningTokens = 10, totalTokens = 50),
            ),
        )!!
        assertEquals(100, summed.promptTokens)
        assertEquals(50, summed.completionTokens)
        assertEquals(10, summed.reasoningTokens)
        assertEquals(170, summed.totalTokens)
        assertTrue(summed.hasPrompt && summed.hasCompletion && summed.hasReasoning)
    }

    @Test fun `sumMessages covers all conversation branches and ignores usage-less messages`() {
        val messages = listOf(
            node("u1", Role.USER),
            node("a1", Role.ASSISTANT, usage = TokenUsage(promptTokens = 10, completionTokens = 5)),
            node("a2", Role.ASSISTANT, usage = TokenUsage(promptTokens = 20, completionTokens = 7)),
            node("a3", Role.ASSISTANT),
        )
        val totals = ChatUsageMath.sumMessages(messages)!!
        assertEquals(30, totals.promptTokens)
        assertEquals(12, totals.completionTokens)
        assertEquals(42, totals.totalTokens)
        assertNull(ChatUsageMath.sumMessages(listOf(node("a", Role.ASSISTANT))))
    }

    @Test fun `context limit prefers model window and falls back to default`() {
        val declared = ModelInfo(profileId = "p", modelId = "m", contextWindow = 128000)
        assertEquals(128000, ChatUsageMath.contextLimitTokens(declared))
        assertFalse(ChatUsageMath.usesDefaultContextLimit(declared))

        val missing = ModelInfo(profileId = "p", modelId = "m")
        assertEquals(ContextBudget.DEFAULT_MAX_INPUT_TOKENS, ChatUsageMath.contextLimitTokens(missing))
        assertTrue(ChatUsageMath.usesDefaultContextLimit(missing))
        assertTrue(ChatUsageMath.usesDefaultContextLimit(null))
    }

    @Test fun `context estimate follows eligibility and charges images`() {
        val path = listOf(
            node("u1", Role.USER, content = "abcd"),
            node("a1", Role.ASSISTANT, status = MessageStatus.FAILED, content = "ignored failed reply"),
            node("a2", Role.ASSISTANT, usage = TokenUsage(promptTokens = 1), content = "abcd"),
            node(
                "u2",
                Role.USER,
                status = MessageStatus.PENDING,
                content = "abcd",
                attachmentIds = listOf("att-1", "att-2"),
            ),
        )
        assertEquals(1, ContextBudget.estimateTokens("abcd"))
        val expected = 1 + 1 + 1 + 2 * ContextBudget.IMAGE_TOKEN_ESTIMATE
        assertEquals(expected, ChatUsageMath.estimateContextTokens(path))
        assertEquals(0, ChatUsageMath.estimateContextTokens(emptyList()))
    }

    @Test fun `context estimate charges documents by text size instead of image units`() {
        val user = node(
            "u1",
            Role.USER,
            content = "abcd",
            attachmentIds = listOf("doc-1", "img-1"),
        )
        val metrics = AttachmentContextMetrics(
            attachmentMessageIds = setOf("u1"),
            imageCountByMessageId = mapOf("u1" to 1),
            documentCountByMessageId = mapOf("u1" to 1),
            documentTokenEstimatesByMessageId = mapOf("u1" to listOf(500)),
        )
        val expected = 1 + ContextBudget.IMAGE_TOKEN_ESTIMATE + 500 + 64
        val actual = ChatUsageMath.estimateContextTokens(listOf(user), attachmentMetrics = metrics)
        assertEquals(expected, actual)
        assertTrue(actual < 1 + 2 * ContextBudget.IMAGE_TOKEN_ESTIMATE)
    }

    @Test fun `context estimate skips documents whose text file is unavailable`() {
        val user = node(
            "u1",
            Role.USER,
            content = "abcd",
            attachmentIds = listOf("doc-1"),
        )
        val metrics = AttachmentContextMetrics(
            attachmentMessageIds = setOf("u1"),
        )
        assertEquals(1, ChatUsageMath.estimateContextTokens(listOf(user), attachmentMetrics = metrics))
    }

    @Test fun `tracker prefers reported prompt tokens otherwise estimates and caches`() {
        val tracker = ChatUsageTracker()
        val model = ModelInfo(profileId = "p", modelId = "m", contextWindow = 128000)
        val user = node("u1", Role.USER, content = "abcd")
        val assistant = node("a1", Role.ASSISTANT, content = "abcd")
        val path = listOf(user, assistant)
        val all = path

        val estimated = tracker.contextUsage(path, path, all, assistant.id, model)
        assertEquals(2, estimated.usedTokens)
        assertTrue(estimated.estimated)
        assertFalse(estimated.defaultLimit)
        assertEquals(128000, estimated.limitTokens)

        val withUsage = assistant.copy(usage = TokenUsage(promptTokens = 3, completionTokens = 2))
        val pathWithUsage = listOf(user, withUsage)
        val reported = tracker.contextUsage(
            displayPath = pathWithUsage,
            estimatePath = pathWithUsage,
            allMessages = listOf(user, withUsage),
            activeLeafId = withUsage.id,
            model = model,
        )
        assertEquals(3, reported.usedTokens)
        assertFalse(reported.estimated)

        val fallback = tracker.contextUsage(path, path, all, assistant.id, null)
        assertEquals(ContextBudget.DEFAULT_MAX_INPUT_TOKENS, fallback.limitTokens)
        assertTrue(fallback.defaultLimit)
        assertEquals(2, fallback.usedTokens)
    }

    @Test fun `tracker invalidates cached estimate when attachment metrics change`() {
        val tracker = ChatUsageTracker()
        val model = ModelInfo(profileId = "p", modelId = "m", contextWindow = 128000)
        val user = node("u1", Role.USER, content = "abcd", attachmentIds = listOf("doc-1"))
        val assistant = node("a1", Role.ASSISTANT, content = "abcd")
        val path = listOf(user, assistant)

        val legacy = tracker.contextUsage(path, path, path, assistant.id, model)
        assertEquals(2 + ContextBudget.IMAGE_TOKEN_ESTIMATE, legacy.usedTokens)

        val metrics = AttachmentContextMetrics(
            attachmentMessageIds = setOf("u1"),
            documentCountByMessageId = mapOf("u1" to 1),
            documentTokenEstimatesByMessageId = mapOf("u1" to listOf(300)),
        )
        val corrected = tracker.contextUsage(
            displayPath = path,
            estimatePath = path,
            allMessages = path,
            activeLeafId = assistant.id,
            model = model,
            attachmentMetrics = metrics,
        )
        assertEquals(2 + 300 + 64, corrected.usedTokens)
    }

    @Test fun `tracker session sum includes live usage once and caches by list identity`() {
        val tracker = ChatUsageTracker()
        val older = node("a1", Role.ASSISTANT, usage = TokenUsage(promptTokens = 10, completionTokens = 5))
        val placeholder = node("a2", Role.ASSISTANT, status = MessageStatus.STREAMING)
        val all = listOf(node("u1", Role.USER), older, placeholder)
        val live = placeholder.copy(
            status = MessageStatus.STREAMING,
            usage = TokenUsage(promptTokens = 20, completionTokens = 7),
        )
        val liveFirst = tracker.sessionUsage(all, live)!!
        assertEquals(30, liveFirst.promptTokens)
        assertEquals(12, liveFirst.completionTokens)
        assertEquals(42, liveFirst.totalTokens)

        // The persisted list now carries the same usage: live must not be added again.
        val persisted = listOf(node("u1", Role.USER), older, placeholder.copy(usage = live.usage))
        val afterPersist = tracker.sessionUsage(persisted, live)!!
        assertEquals(30, afterPersist.promptTokens)
        assertEquals(42, afterPersist.totalTokens)
        assertNull(tracker.sessionUsage(emptyList(), null))
    }

    @Test fun `numbers are grouped by locale`() {
        assertEquals("3,120", ChatUsageMath.formatNumber(3120, java.util.Locale.US))
        assertEquals("3.120", ChatUsageMath.formatNumber(3120, java.util.Locale.GERMANY))
    }

    @Test fun `cache hit percent uses protocol correct denominator`() {
        val openai = TokenUsage(promptTokens = 1000, cachedTokens = 400, protocol = "OPENAI_CHAT_COMPLETIONS")
        assertEquals(40.0, ChatUsageMath.cacheHitPercent(openai)!!, 0.001)
        val anthropic = TokenUsage(promptTokens = 600, cachedTokens = 400, protocol = "ANTHROPIC_MESSAGES")
        assertEquals(40.0, ChatUsageMath.cacheHitPercent(anthropic)!!, 0.001)
        assertNull(ChatUsageMath.cacheHitPercent(TokenUsage(promptTokens = 1000)))
        assertNull(ChatUsageMath.cacheHitPercent(TokenUsage(promptTokens = 0, cachedTokens = 0)))
    }

    @Test fun `prompt delta percent prefers provider field and falls back to estimate`() {
        val computed = TokenUsage(promptTokens = 1000, estimatedPromptTokens = 1200)
        assertEquals(20.0, ChatUsageMath.promptDeltaPercent(computed)!!, 0.001)
        val reported = TokenUsage(
            promptTokens = 1000,
            estimatedPromptTokens = 1200,
            promptDeltaPercent = 18.5,
        )
        assertEquals(18.5, ChatUsageMath.promptDeltaPercent(reported)!!, 0.001)
        assertNull(ChatUsageMath.promptDeltaPercent(TokenUsage(promptTokens = 1000)))
        assertNull(ChatUsageMath.promptDeltaPercent(TokenUsage(promptTokens = 0, estimatedPromptTokens = 12)))
    }
}
