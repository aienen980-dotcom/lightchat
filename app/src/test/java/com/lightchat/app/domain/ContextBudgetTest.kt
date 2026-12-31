package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.network.WireMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextBudgetTest {

    private fun node(
        id: String,
        role: Role,
        status: MessageStatus = MessageStatus.COMPLETED,
        content: String,
        createdAt: Long = 0L,
    ): MessageNode = MessageNode(
        id = id,
        conversationId = "conv-1",
        parentId = null,
        role = role,
        content = content,
        status = status,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    private fun user(
        id: String,
        content: String,
        status: MessageStatus = MessageStatus.COMPLETED,
        createdAt: Long = 0L,
    ): MessageNode = node(id, Role.USER, status, content, createdAt)

    private fun assistant(
        id: String,
        content: String,
        status: MessageStatus = MessageStatus.COMPLETED,
        createdAt: Long = 0L,
    ): MessageNode = node(id, Role.ASSISTANT, status, content, createdAt)

    // ----- estimateTokens -----

    @Test
    fun estimateTokens_emptyAndWhitespaceOnlyIsZero() {
        assertEquals(0, ContextBudget.estimateTokens(""))
        assertEquals(0, ContextBudget.estimateTokens("   "))
        assertEquals(0, ContextBudget.estimateTokens("\n\t \r\n"))
    }

    @Test
    fun estimateTokens_latinTextUsesFourCharsPerTokenRoundedUp() {
        assertEquals(1, ContextBudget.estimateTokens("a"))
        assertEquals(1, ContextBudget.estimateTokens("abcd"))
        assertEquals(2, ContextBudget.estimateTokens("abcde"))
        assertEquals(2, ContextBudget.estimateTokens("hello"))
        assertEquals(2, ContextBudget.estimateTokens("abcdefgh"))
        assertEquals(3, ContextBudget.estimateTokens("hello world"))
        assertEquals(100, ContextBudget.estimateTokens("a".repeat(400)))
    }

    @Test
    fun estimateTokens_cjkCharactersCountOneEach() {
        assertEquals(4, ContextBudget.estimateTokens("你好世界"))
        assertEquals(1, ContextBudget.estimateTokens("你"))
        // 3 CJK code points (你, 好, ，) + 5 latin chars -> 3 + ceil(5/4) = 5
        assertEquals(5, ContextBudget.estimateTokens("你好，world"))
        // 2 CJK + 2 latin -> 2 + ceil(2/4) = 3
        assertEquals(3, ContextBudget.estimateTokens("hi世界"))
    }

    @Test
    fun estimateTokens_collapsesWhitespaceRuns() {
        val compact = ContextBudget.estimateTokens("a b")
        assertEquals(compact, ContextBudget.estimateTokens("  a   b  "))
        assertEquals(compact, ContextBudget.estimateTokens("a\nb"))
        assertEquals(compact, ContextBudget.estimateTokens("a\t \t b"))
        // Leading/trailing whitespace never adds tokens.
        assertEquals(ContextBudget.estimateTokens("hello"), ContextBudget.estimateTokens("  hello  "))
    }

    @Test
    fun estimateTokens_surrogatePairsAreCountedAsSingleCodePoints() {
        // Four emoji = four non-CJK code points -> ceil(4/4) = 1 token.
        assertEquals(1, ContextBudget.estimateTokens("😀😀😀😀"))
        // A single emoji still costs one token (minimum for non-empty text).
        assertEquals(1, ContextBudget.estimateTokens("😀"))
    }

    @Test
    fun estimateTokens_isDeterministicForTheSameInput() {
        val text = "Line one with English\n第二行中文内容，包含标点。\n```kotlin\nval x = 1\n```"
        val first = ContextBudget.estimateTokens(text)
        repeat(5) { assertEquals(first, ContextBudget.estimateTokens(text)) }
        assertTrue(first > 0)
    }

    // ----- buildContext: eligibility -----

    @Test
    fun buildContext_emptyPathReturnsEmptyContext() {
        val context = ContextBudget.buildContext(emptyList())
        assertEquals(emptyList<WireMessage>(), context.messages)
        assertEquals(0, context.droppedCount)
    }

    @Test
    fun buildContext_onlyEligibleMessagesAreSentAndSkippedOnesAreNotCountedAsDropped() {
        val path = listOf(
            user("u1", "hello", createdAt = 1),
            assistant("a1", "world", createdAt = 2),
            assistant("aFail", "boom", status = MessageStatus.FAILED, createdAt = 3),
            assistant("aCancel", "partial", status = MessageStatus.CANCELLED, createdAt = 4),
            assistant("aInterrupt", "interrupted", status = MessageStatus.INTERRUPTED, createdAt = 5),
            assistant("aStream", "streaming", status = MessageStatus.STREAMING, createdAt = 6),
            user("uStream", "streaming user", status = MessageStatus.STREAMING, createdAt = 7),
            user("uFail", "failed user", status = MessageStatus.FAILED, createdAt = 8),
            user("uCancel", "cancelled user", status = MessageStatus.CANCELLED, createdAt = 9),
            user("uPending", "pending question", status = MessageStatus.PENDING, createdAt = 10),
            assistant("aStream2", "streaming answer", status = MessageStatus.STREAMING, createdAt = 11),
            node("sys", Role.SYSTEM, MessageStatus.COMPLETED, "system prompt", createdAt = 12),
            user("uBlank", "   \n\t ", createdAt = 13),
            assistant("aBlank", "", createdAt = 14),
            assistant("aFinal", "final answer", status = MessageStatus.COMPLETED, createdAt = 15),
        )

        val context = ContextBudget.buildContext(path)

        assertEquals(0, context.droppedCount)
        assertEquals(
            listOf("hello", "world", "pending question", "final answer"),
            context.messages.map { it.content },
        )
        assertEquals(
            listOf("user", "assistant", "user", "assistant"),
            context.messages.map { it.role },
        )
    }

    @Test
    fun buildContext_skipsOnlyIneligibleMessages() {
        val path = listOf(
            assistant("aFail", "failed", status = MessageStatus.FAILED),
            assistant("aCancel", "cancelled", status = MessageStatus.CANCELLED),
            assistant("aInterrupt", "interrupted", status = MessageStatus.INTERRUPTED),
            assistant("aStream", "streaming", status = MessageStatus.STREAMING),
            node("sys", Role.SYSTEM, MessageStatus.COMPLETED, "system"),
        )

        val context = ContextBudget.buildContext(path)

        assertTrue(context.messages.isEmpty())
        assertEquals(0, context.droppedCount)
    }

    @Test
    fun buildContext_userPendingAndCompletedAreBothEligible() {
        val path = listOf(
            user("u1", "completed", createdAt = 1),
            node("u2", Role.USER, MessageStatus.PENDING, "pending", createdAt = 2),
        )

        val context = ContextBudget.buildContext(path)

        assertEquals(listOf("completed", "pending"), context.messages.map { it.content })
        assertTrue(context.messages.all { it.role == "user" })
    }

    // ----- buildContext: budget -----

    @Test
    fun buildContext_keepsMessagesInRootToLeafOrder() {
        val path = listOf(
            user("u1", "first", createdAt = 1),
            assistant("a1", "second", createdAt = 2),
            user("u2", "third", createdAt = 3),
            assistant("a2", "fourth", createdAt = 4),
        )

        val context = ContextBudget.buildContext(path)

        assertEquals(listOf("first", "second", "third", "fourth"), context.messages.map { it.content })
        assertEquals(0, context.droppedCount)
    }

    @Test
    fun buildContext_dropsOldestMessagesToFitTheBudget() {
        // Each 40-char latin message is ceil(40/4) = 10 tokens.
        val path = listOf(
            user("u1", "a".repeat(40)),
            assistant("a1", "b".repeat(40)),
            user("u2", "c".repeat(40)),
            assistant("a2", "d".repeat(40)),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 25)

        assertEquals(2, context.droppedCount)
        assertEquals(listOf("c".repeat(40), "d".repeat(40)), context.messages.map { it.content })
        assertEquals(listOf("user", "assistant"), context.messages.map { it.role })
    }

    @Test
    fun buildContext_fitsExactlyWhenBudgetEqualsUsedTokens() {
        val path = listOf(
            user("u1", "a".repeat(40)),
            assistant("a1", "b".repeat(40)),
            user("u2", "c".repeat(40)),
            assistant("a2", "d".repeat(40)),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 20)

        assertEquals(2, context.droppedCount)
        assertEquals(listOf("c".repeat(40), "d".repeat(40)), context.messages.map { it.content })
    }

    @Test
    fun buildContext_oneTokenShortDropsOneMoreMessage() {
        val path = listOf(
            user("u1", "a".repeat(40)),
            assistant("a1", "b".repeat(40)),
            user("u2", "c".repeat(40)),
            assistant("a2", "d".repeat(40)),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 19)

        assertEquals(3, context.droppedCount)
        assertEquals(listOf("d".repeat(40)), context.messages.map { it.content })
    }

    @Test
    fun buildContext_zeroBudgetStillKeepsNewestMessage() {
        val path = listOf(
            user("u1", "old"),
            assistant("a1", "newest"),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 0)

        assertEquals(1, context.droppedCount)
        assertEquals(listOf("newest"), context.messages.map { it.content })
    }

    @Test
    fun buildContext_alwaysRetainsNewestMessageEvenIfItAloneExceedsBudget() {
        val huge = "x".repeat(4000) // 1000 tokens
        val path = listOf(
            user("u1", "older"),
            assistant("a1", huge),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 5)

        assertEquals(1, context.droppedCount)
        assertEquals(listOf(huge), context.messages.map { it.content })
        assertEquals("assistant", context.messages.single().role)
    }

    @Test
    fun buildContext_singleHugeMessageIsKeptWithoutBeingCountedAsDropped() {
        val huge = "x".repeat(4000)
        val context = ContextBudget.buildContext(listOf(assistant("a1", huge)), maxInputTokens = 5)

        assertEquals(0, context.droppedCount)
        assertEquals(1, context.messages.size)
        assertEquals(huge, context.messages.single().content)
    }

    @Test
    fun buildContext_ineligibleMessagesDoNotConsumeBudget() {
        // Budget fits exactly two 10-token messages. The failed/streaming
        // assistant messages in between have content but must not eat budget.
        val path = listOf(
            user("u1", "a".repeat(40)),
            assistant("a1", "b".repeat(40)),
            assistant("aFail", "f".repeat(400), status = MessageStatus.FAILED),
            assistant("aStream", "s".repeat(400), status = MessageStatus.STREAMING),
            user("u2", "c".repeat(40)),
            assistant("a2", "d".repeat(40)),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 20)

        assertEquals(2, context.droppedCount)
        assertEquals(listOf("c".repeat(40), "d".repeat(40)), context.messages.map { it.content })
    }

    @Test
    fun buildContext_defaultBudgetKeepsNormalConversations() {
        val path = (0 until 40).map { index ->
            if (index % 2 == 0) {
                user("u$index", "用户消息$index", createdAt = index.toLong())
            } else {
                assistant("a$index", "回复$index", createdAt = index.toLong())
            }
        }

        val context = ContextBudget.buildContext(path)

        assertEquals(40, context.messages.size)
        assertEquals(0, context.droppedCount)
        assertEquals("用户消息0", context.messages.first().content)
        assertEquals("回复39", context.messages.last().content)
    }

    @Test
    fun buildContext_defaultBudgetDropsOldestWhenExceeded() {
        // 200 messages of 400 latin chars = 100 tokens each -> 20000 tokens.
        val path = (0 until 200).map { index ->
            assistant("a$index", "x".repeat(400), createdAt = index.toLong())
        }

        val context = ContextBudget.buildContext(path)

        // 12000 / 100 = 120 newest messages fit, but the kept window would be
        // all ASSISTANT messages. Turn-aware trimming keeps only the newest one.
        assertEquals(1, context.messages.size)
        assertEquals(199, context.droppedCount)
        assertEquals(200, context.droppedCount + context.messages.size)
        assertEquals("x".repeat(400), context.messages.first().content)
        assertEquals("x".repeat(400), context.messages.last().content)
        assertEquals("assistant", context.messages.single().role)
    }

    // ----- buildContext: turn-aware trimming -----

    @Test
    fun buildContext_dropsOrphanAssistantLeftAtWindowStart() {
        // u1=100 tokens, a1=100 tokens, u2=10 tokens. Budget 110 fits a1+u2,
        // but a1 would start the context without the u1 prompt it answered.
        val path = listOf(
            user("u1", "a".repeat(400)),
            assistant("a1", "b".repeat(400)),
            user("u2", "c".repeat(40)),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 110)

        assertEquals(2, context.droppedCount)
        assertEquals(1, context.messages.size)
        assertEquals("user", context.messages.single().role)
        assertEquals("c".repeat(40), context.messages.single().content)
    }

    @Test
    fun buildContext_dropsSeveralLeadingAssistantsButKeepsCompleteTurn() {
        // Budget fits a1 + a2 + u3 + a3; a1/a2 are orphaned and must go, while
        // u3+a3 remain a complete turn.
        val path = listOf(
            user("u1", "first prompt ".repeat(40)), // 140 tokens
            assistant("a1", "a".repeat(40)), // 10
            assistant("a2", "b".repeat(40)), // 10
            user("u3", "c".repeat(40)), // 10
            assistant("a3", "d".repeat(40)), // 10
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 40)

        assertEquals(3, context.droppedCount)
        assertEquals(listOf("user", "assistant"), context.messages.map { it.role })
        assertEquals(listOf("c".repeat(40), "d".repeat(40)), context.messages.map { it.content })
        assertEquals(20, context.estimatedTokens)
        assertEquals(20, context.remainingTokens)
        assertEquals(null, context.droppedSummary)
    }

    @Test
    fun buildContext_reclaimedOrphanCostsAllowBoundedDigest() {
        val path = listOf(
            user("old", "x".repeat(400)),
            assistant("orphan1", "a".repeat(120)),
            assistant("orphan2", "b".repeat(120)),
            user("new", "c".repeat(40)),
            assistant("reply", "d".repeat(40)),
        )
        val context = ContextBudget.buildContext(path, maxInputTokens = 80)
        assertEquals(listOf("new", "reply"), context.keptMessageIds)
        assertEquals(3, context.droppedCount)
        assertTrue(context.droppedSummaryTokens > 0)
        assertEquals(20 + context.droppedSummaryTokens, context.estimatedTokens)
        assertEquals(60 - context.droppedSummaryTokens, context.remainingTokens)
    }

    @Test
    fun buildContext_keepsNewestAssistantAloneWhenItIsTheOnlyMessageInWindow() {
        val path = listOf(
            user("u1", "a".repeat(400)),
            assistant("a1", "b".repeat(400)),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 100)

        assertEquals(1, context.droppedCount)
        assertEquals("assistant", context.messages.single().role)
        assertEquals("b".repeat(400), context.messages.single().content)
    }

    @Test
    fun buildContext_turnAwareTrimRespectsBudgetWhenFirstMessageIsUser() {
        // Window starts with USER: no extra trim, original budget behavior holds.
        val path = listOf(
            user("u1", "a".repeat(40)),
            assistant("a1", "b".repeat(40)),
            user("u2", "c".repeat(40)),
            assistant("a2", "d".repeat(40)),
        )

        val context = ContextBudget.buildContext(path, maxInputTokens = 25)

        assertEquals(2, context.droppedCount)
        assertEquals(listOf("c".repeat(40), "d".repeat(40)), context.messages.map { it.content })
        assertEquals("user", context.messages.first().role)
    }

    @Test
    fun buildContext_budgetIsRespectedForAccumulatedCost() {
        // 50 messages of 400 latin chars = 100 tokens each -> 5000 tokens.
        val path = (0 until 50).map { index ->
            user("u$index", "y".repeat(400), createdAt = index.toLong())
        }

        val context = ContextBudget.buildContext(path, maxInputTokens = 1000)

        // 1000 / 100 = 10 newest messages fit.
        assertEquals(10, context.messages.size)
        assertEquals(40, context.droppedCount)
        assertEquals("y".repeat(400), context.messages.first().content)
    }

    @Test
    fun buildContext_negativeBudgetIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ContextBudget.buildContext(emptyList(), maxInputTokens = -1)
        }
    }

    @Test
    fun buildContext_keeps_image_only_user_message_when_attachments_are_counted() {
        val path = listOf(user("u1", ""))
        val counts = mapOf("u1" to 1)

        val firstPass = ContextBudget.buildContext(path, imageCountByMessageId = counts)
        assertEquals(listOf("u1"), firstPass.keptMessageIds)
        assertEquals("", firstPass.messages.single().content)

        val wireImage = com.lightchat.app.network.WireImage("image/jpeg", "QUJD")
        val secondPass = ContextBudget.buildContext(
            path,
            imageCountByMessageId = counts,
            imagesByMessageId = mapOf("u1" to listOf(wireImage)),
        )
        assertEquals(listOf(wireImage), secondPass.messages.single().images)
    }

    @Test
    fun buildContext_omits_image_only_message_without_attachment_counts() {
        val context = ContextBudget.buildContext(listOf(user("u1", "")))
        assertTrue(context.messages.isEmpty())
        assertEquals(0, context.keptMessageIds.size)
    }

    @Test
    fun buildContext_charges_image_tokens_and_drops_old_image_message() {
        val path = listOf(
            user("u1", ""),
            assistant("a1", "ok"),
            user("u2", "hi"),
        )
        val counts = mapOf("u1" to 1)

        val fits = ContextBudget.buildContext(path, maxInputTokens = 1030, imageCountByMessageId = counts)
        assertEquals(listOf("u1", "a1", "u2"), fits.keptMessageIds)

        val dropped = ContextBudget.buildContext(path, maxInputTokens = 1025, imageCountByMessageId = counts)
        assertEquals(listOf("u2"), dropped.keptMessageIds)
        assertEquals(2, dropped.droppedCount)
    }

    @Test
    fun inputBudget_reservesOutputRoomForDeclaredContextWindow() {
        assertEquals(
            ContextBudget.DEFAULT_MAX_INPUT_TOKENS,
            ContextBudget.inputBudgetTokens(null),
        )
        assertEquals(
            ContextBudget.DEFAULT_MAX_INPUT_TOKENS,
            ContextBudget.inputBudgetTokens(0),
        )
        assertEquals(
            ContextBudget.DEFAULT_MAX_INPUT_TOKENS,
            ContextBudget.inputBudgetTokens(-10),
        )
        assertEquals(115_200, ContextBudget.inputBudgetTokens(128_000))
        assertEquals(3_072, ContextBudget.inputBudgetTokens(4_096))
        assertEquals(256, ContextBudget.inputBudgetTokens(512))
        assertEquals(1, ContextBudget.inputBudgetTokens(1))
    }

    @Test
    fun inputBudget_keepsLargeModelWindowUncapped() {
        assertEquals(967_232, ContextBudget.inputBudgetTokens(1_000_000))
    }

    @Test
    fun buildContext_limitsMessageCountToNewestEligibleMessages() {
        val path = listOf(
            user("u1", "one"),
            assistant("a1", "two"),
            user("u2", "three"),
            assistant("a2", "four"),
            user("u3", "five"),
        )
        val limited = ContextBudget.buildContext(path, maxMessages = 3)
        assertEquals(listOf("u2", "a2", "u3"), limited.keptMessageIds)
        assertEquals(2, limited.droppedCount)

        val single = ContextBudget.buildContext(path, maxMessages = 1)
        assertEquals(listOf("u3"), single.keptMessageIds)
        assertEquals(4, single.droppedCount)
    }

    @Test
    fun buildContext_reportsEstimatedAndRemainingWithoutDroppedSummaryWhenNothingIsDropped() {
        val path = listOf(
            user("u1", "a".repeat(400)),
            assistant("a1", "b".repeat(400)),
            user("u2", "c".repeat(400)),
        )
        val context = ContextBudget.buildContext(path, maxInputTokens = 1000)
        assertEquals(0, context.droppedCount)
        assertEquals(300, context.estimatedTokens)
        assertEquals(700, context.remainingTokens)
        assertEquals(null, context.droppedSummary)
        assertEquals(0, context.droppedSummaryTokens)
    }

    @Test
    fun buildContext_attachesExtractiveDigestForDroppedMessagesWhenBudgetAllows() {
        val old = assistant("a1", "old answer " + "x".repeat(500))
        val mid = user("u2", "y".repeat(200)) // 50 tokens
        val newest = user("u3", "z".repeat(3600)) // 900 tokens
        val context = ContextBudget.buildContext(
            listOf(old, mid, newest),
            maxInputTokens = 1000,
        )
        // newest 900 + mid 50 = 950, leaving 50 for the digest.
        assertEquals(1, context.droppedCount)
        assertEquals(listOf("u2", "u3"), context.keptMessageIds)
        val digest = context.droppedSummary
        assertTrue(digest != null && digest.startsWith("助手：old answer"))
        assertTrue(digest!!.length <= 80)
        assertTrue(context.droppedSummaryTokens > 0)
        assertEquals(950 + context.droppedSummaryTokens, context.estimatedTokens)
        assertEquals(
            1000,
            context.estimatedTokens + context.remainingTokens,
        )
    }

    @Test
    fun buildContext_digestDoesNotQuoteTheSourcesAppendix() {
        val old = assistant(
            "a1",
            "final answer " + "w".repeat(300) + "\n---\n**Sources**\n1. Secret title — example.com",
        )
        val newest = user("u2", "z".repeat(3400))
        val context = ContextBudget.buildContext(
            listOf(old, newest),
            maxInputTokens = 900,
        )
        val digest = context.droppedSummary
        assertTrue(digest != null && digest.contains("final answer"))
        assertTrue(!digest!!.contains("Sources"))
        assertTrue(!digest.contains("Secret title"))
    }
}
