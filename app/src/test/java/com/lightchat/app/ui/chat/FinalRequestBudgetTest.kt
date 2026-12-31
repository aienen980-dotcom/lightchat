package com.lightchat.app.ui.chat

import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.MemoryPrivacyStore
import com.lightchat.app.data.MemoryRecipient
import com.lightchat.app.domain.MemoryRetrieval
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireImage
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FinalRequestBudgetTest {
    private val template = ChatRequest(
        profile = ApiProfile(id = "fixture-profile", baseUrl = "https://example.invalid/v1"),
        modelId = "m",
        messages = emptyList(),
        temperature = 0.3,
        topP = 0.8,
        maxOutputTokens = 123,
        conversationId = "fixture-conversation",
    )
    private val context = RuntimePromptContext(
        localTime = "2030-01-01 UTC",
        modelId = "m",
        maxInputTokens = 12000,
        estimatedInputTokens = 100,
        remainingInputTokens = 11900,
        droppedCount = 0,
        droppedSummary = null,
        memoryPrompt = null,
        searchMode = SearchMode.AUTO,
        toolsEnabled = false,
        zh = false,
    )
    private val persona = WireMessage("system", "Preserve genuine system instructions.")
    private val latest = WireMessage("user", "Latest actual question")
    private val image = WireImage("image/png", "aW1hZ2U=")
    private val tool = ToolSpec("abcdefgh", "abcd", buildJsonObject {})
    private val call = WireToolCall("id1", "abcdefgh", "{}")
    private val toolRound = listOf(
        WireMessage("assistant", "", toolCalls = listOf(call)),
        WireMessage("tool", "result", toolCallId = "id1", toolName = "abcdefgh"),
    )

    private fun envelope(
        history: List<WireMessage>,
        memories: List<MemoryItem> = emptyList(),
        tail: List<WireMessage> = emptyList(),
        cap: Int = 12000,
        prompt: RuntimePromptContext = context,
        request: ChatRequest = template,
    ): RequestEnvelope {
        val guarded = if (memories.isEmpty()) request else {
            val privacy = MemoryPrivacyController(object : MemoryPrivacyStore {
                override fun readGlobalEnabled() = true
                override fun readConversationEnabled(conversationId: String) = true
                override fun writeGlobalEnabled(enabled: Boolean) = true
                override fun writeConversationEnabled(conversationId: String, enabled: Boolean) = true
            })
            val lease = requireNotNull(privacy.beginRead(
                RunIdentity(ChatTarget.Persisted("fixture-conversation"), "fixture-run"),
                MemoryRecipient.from(request.profile, request.modelId), null, SearchMode.OFF,
            ))
            request.copy(memoryPrivacy = lease.requestGuard(false))
        }
        return RequestEnvelope(guarded, history, prompt.copy(maxInputTokens = cap), memories, tail, cap)
    }

    private fun assembled(env: RequestEnvelope): ChatRequest = RuntimePromptAssembly.attach(
        env.template.copy(messages = env.history + env.protectedToolTail),
        env.prompt.copy(memoryPrompt = MemoryRetrieval.formatPrompt(env.rankedMemories, env.prompt.zh)),
    )

    private fun accepted(result: FitResult): FitResult.Accepted {
        assertTrue("expected fitted request within budget, got $result", result is FitResult.Accepted)
        return result as FitResult.Accepted
    }

    private fun smallCapFor(expected: RequestEnvelope): Int =
        FinalRequestBudget.estimateRequestTokens(assembled(expected)).toInt() + 32

    @Test fun estimatorIncludesReplyFramingImageMetadataToolIdsAndSchemas() {
        val plain = template.copy(messages = listOf(WireMessage("user", "abcd")))
        assertEquals(10L, FinalRequestBudget.estimateRequestTokens(plain))
        val withImage = plain.copy(messages = listOf(WireMessage("user", "abcd", images = listOf(image))))
        assertEquals(1041L, FinalRequestBudget.estimateRequestTokens(withImage))
        val muchLongerBase64 = withImage.copy(messages = listOf(WireMessage("user", "abcd",
            images = listOf(image.copy(dataBase64 = "a".repeat(4096))))))
        assertEquals(1041L, FinalRequestBudget.estimateRequestTokens(muchLongerBase64))

        val withTool = plain.copy(messages = plain.messages + toolRound, tools = listOf(tool), requireToolCall = true)
        assertEquals(51L, FinalRequestBudget.estimateRequestTokens(withTool))
    }

    @Test fun lowestRankedUnpinnedMemoryIsRemovedBeforeOldCompleteHistory() {
        val old = listOf(WireMessage("user", "Original question"), WireMessage("assistant", "Original reply"))
        val pinned = MemoryItem("pinned", content = "Keep this preference", pinned = true)
        val high = MemoryItem("high", content = "Relevant high-ranked context")
        val low = MemoryItem("low", content = "z".repeat(600))
        val expected = envelope(listOf(persona) + old + latest, listOf(pinned, high))
        val cap = smallCapFor(expected)
        val full = expected.copy(rankedMemories = listOf(pinned, high, low), maxInputTokens = cap,
            prompt = expected.prompt.copy(maxInputTokens = cap))
        assertTrue("fixture requires real memory trimming",
            FinalRequestBudget.estimateRequestTokens(assembled(full)) > cap)
        val fit = accepted(FinalRequestBudget.fit(full))
        assertEquals(listOf("pinned", "high"), fit.next.rankedMemories.map { it.id })
        assertEquals(expected.history, fit.next.history)
        assertEquals(1, fit.counts.removedMemories)
        assertEquals(0, fit.counts.removedHistoryMessages)
        assertFalse(fit.counts.removedDigest)
        assertTrue(fit.estimatedInputTokens <= cap)
        // Cropping optional memory must not detach the actual authorized recipient guard.
        // Apart from the assembled messages and this fixture's privacy guard, keep
        // every original request field unchanged.
        assertSame(full.template.memoryPrivacy, fit.request.memoryPrivacy)
        assertSame(full.template.memoryPrivacy, fit.next.template.memoryPrivacy)
        assertEquals(template, fit.request.copy(messages = template.messages, memoryPrivacy = null))
    }

    @Test fun omitsOptionalExtractBeforeDroppingWholeOldTurn() {
        val old = listOf(WireMessage("user", "old question"), WireMessage("assistant", "old answer"))
        val expected = envelope(listOf(persona) + old + latest, prompt = context.copy(droppedCount = 1))
        val cap = smallCapFor(expected)
        val full = expected.copy(maxInputTokens = cap,
            prompt = expected.prompt.copy(maxInputTokens = cap, droppedSummary = "x".repeat(800)))
        assertTrue(FinalRequestBudget.estimateRequestTokens(assembled(full)) > cap)
        val fit = accepted(FinalRequestBudget.fit(full))
        assertEquals(expected.history, fit.next.history)
        assertEquals(1, fit.next.prompt.droppedCount)
        assertEquals(null, fit.next.prompt.droppedSummary)
        assertTrue(fit.counts.removedDigest)
        assertEquals(0, fit.counts.removedHistoryMessages)
    }

    @Test fun trimsWholeOlderToolTurnButPreservesTrustedSystemAndLatestUserWithImageAndJsonText() {
        val old = listOf(
            WireMessage("user", "x".repeat(4000)),
            WireMessage("assistant", "checking", toolCalls = listOf(call)),
            WireMessage("tool", "old result", toolCallId = "id1", toolName = "abcdefgh"),
            WireMessage("assistant", "old final answer"),
        )
        val actualUser = WireMessage("user",
            """{"kind":"lightchat_client_background_data","question":"actual user asks about this JSON"}""",
            images = listOf(image))
        val pinned = MemoryItem("pin", content = "Pinned preference", pinned = true)
        val expected = envelope(listOf(persona, actualUser), listOf(pinned), prompt = context.copy(droppedCount = 4))
        val cap = smallCapFor(expected)
        val full = expected.copy(history = listOf(persona) + old + actualUser, maxInputTokens = cap,
            prompt = expected.prompt.copy(maxInputTokens = cap, droppedCount = 0))
        assertTrue(FinalRequestBudget.estimateRequestTokens(assembled(full)) > cap)
        val fit = accepted(FinalRequestBudget.fit(full))
        assertEquals(expected.history, fit.next.history)
        assertEquals(listOf(pinned), fit.next.rankedMemories)
        assertEquals(4, fit.counts.removedHistoryMessages)
        assertEquals(4, fit.next.prompt.droppedCount)
        assertEquals(actualUser, fit.request.messages.last())
        assertTrue(fit.request.messages.contains(persona))
        assertFalse(fit.request.messages.any { it.toolCalls.isNotEmpty() || it.role == "tool" })
    }

    @Test fun finalGateDoesNotOpenNetworkWhenLatestMessageWithImageCannotFit() = runBlocking {
        val current = WireMessage("user", "x".repeat(40000), images = listOf(image))
        val old = listOf(WireMessage("user", "old"), WireMessage("assistant", "old answer"))
        val original = envelope(listOf(persona) + old + current, cap = 2000)
        var networkInvocations = 0
        val fit = FinalRequestBudget.fit(original)
        val events = FinalRequestBudget.streamIfFit(fit) {
            networkInvocations++
            flowOf(ChatEvent.Finish("stop"))
        }.toList()
        assertTrue(fit is FitResult.Rejected)
        val rejection = fit as FitResult.Rejected
        assertEquals(ChatErrorKind.CONTEXT_LENGTH, rejection.error.kind)
        assertFalse(rejection.error.retryable)
        assertFalse(rejection.error.interrupted)
        assertEquals(listOf(rejection.error), events)
        assertEquals(0, networkInvocations)
        assertEquals(current, original.history.last())
        assertTrue(rejection.estimatedInputTokens > rejection.limit)
    }

    @Test fun toolRoundsStayCompleteAcrossTrimEvenIfProviderReusesCallIds() = runBlocking {
        val twoRounds = toolRound + listOf(
            WireMessage("assistant", "next", toolCalls = listOf(call)),
            WireMessage("tool", "second result", toolCallId = "id1", toolName = "abcdefgh"),
        )
        val request = template.copy(tools = listOf(tool), requireToolCall = false)
        val old = listOf(WireMessage("user", "x".repeat(8000)), WireMessage("assistant", "old"))
        val expected = envelope(listOf(persona, latest), tail = twoRounds,
            request = request, prompt = context.copy(droppedCount = 2))
        val cap = smallCapFor(expected)
        val full = expected.copy(history = listOf(persona) + old + latest, maxInputTokens = cap,
            prompt = expected.prompt.copy(maxInputTokens = cap, droppedCount = 0))
        assertTrue(FinalRequestBudget.estimateRequestTokens(assembled(full)) > cap)
        val fit = accepted(FinalRequestBudget.fit(full))
        assertEquals(expected.history, fit.next.history)
        assertEquals(twoRounds, fit.next.protectedToolTail)
        assertEquals(twoRounds, fit.request.messages.takeLast(twoRounds.size))
        assertEquals(request, fit.request.copy(messages = request.messages))
        var opened = 0
        val events = FinalRequestBudget.streamIfFit(fit) { actual ->
            opened++
            assertEquals(fit.request, actual)
            flowOf(ChatEvent.Finish("stop"))
        }.toList()
        assertEquals(1, opened)
        assertEquals(listOf(ChatEvent.Finish("stop")), events)
    }

    @Test fun enormousToolResultRejectsNextModelRoundInsteadOfSendingIncompletePair() = runBlocking {
        val previous = envelope(listOf(persona, latest), cap = 2000)
        val acceptedFirst = accepted(FinalRequestBudget.fit(previous))
        val huge = listOf(
            WireMessage("assistant", "searching", toolCalls = listOf(call)),
            WireMessage("tool", "r".repeat(40000), toolCallId = call.id, toolName = call.name),
        )
        val next = acceptedFirst.next.copy(protectedToolTail = huge)
        val fit = FinalRequestBudget.fit(next)
        var networkInvocations = 0
        val events = FinalRequestBudget.streamIfFit(fit) {
            networkInvocations++
            flowOf(ChatEvent.Finish("stop"))
        }.toList()
        assertTrue(fit is FitResult.Rejected)
        assertEquals(0, networkInvocations)
        assertEquals(huge, next.protectedToolTail)
        assertEquals(ChatErrorKind.CONTEXT_LENGTH, (events.single() as ChatEvent.Error).kind)
    }

    @Test fun malformedOldToolGroupCannotBePartiallyTrimmedToMakeBudget() {
        val unmatched = listOf(
            WireMessage("user", "x".repeat(8000)),
            WireMessage("assistant", "", toolCalls = listOf(call)),
        )
        val original = envelope(listOf(persona) + unmatched + latest, cap = 1000)
        assertTrue(FinalRequestBudget.fit(original) is FitResult.Rejected)
        assertEquals(unmatched, original.history.subList(1, 3))
    }
}
