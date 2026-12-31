package com.lightchat.app.network.openai

import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAIStreamDecoderTest {

    private fun newDecoder(vararg secrets: String) = OpenAIStreamDecoder(secrets.toList())

    @Test
    fun textChunksAccumulateAndDoneEmitsSingleFinish() {
        val decoder = newDecoder()
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.TextDelta("Hel"))),
            decoder.handle("""{"choices":[{"index":0,"delta":{"content":"Hel"}}]}"""),
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.TextDelta("lo"))),
            decoder.handle("""{"choices":[{"delta":{"content":"lo"},"finish_reason":"stop"}]}"""),
        )
        assertEquals("stop", decoder.finishReason)
        assertEquals(StreamStep.Done(listOf(ChatEvent.Finish("stop"))), decoder.handle("[DONE]"))
    }

    @Test
    fun doneWithoutFinishReasonEmitsFinishWithNullReason() {
        val decoder = newDecoder()
        assertNull(decoder.finishReason)
        decoder.handle("""{"choices":[{"delta":{"content":"partial"}}]}""")
        assertEquals(StreamStep.Done(listOf(ChatEvent.Finish(null))), decoder.handle(" [DONE] "))
    }

    @Test
    fun doneAfterOnlyMalformedChunksIsAnErrorRatherThanAnEmptySuccess() {
        val decoder = newDecoder()
        assertEquals(StreamStep.Ignore, decoder.handle("not json"))
        val events = (decoder.handle("[DONE]") as StreamStep.Done).events
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertFalse(error.retryable)
    }

    @Test
    fun reasoningContentAndReasoningFallbackAreParsed() {
        val decoder = newDecoder()
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.ReasoningDelta("step 1"))),
            decoder.handle("""{"choices":[{"delta":{"reasoning_content":"step 1"}}]}"""),
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.ReasoningDelta("fallback"))),
            decoder.handle("""{"choices":[{"delta":{"reasoning":"fallback"}}]}"""),
        )
        // reasoning_content wins when a server sends both spellings.
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.ReasoningDelta("preferred"))),
            decoder.handle("""{"choices":[{"delta":{"reasoning_content":"preferred","reasoning":"ignored"}}]}"""),
        )
    }

    @Test
    fun textPartArraysAreConcatenated() {
        val decoder = newDecoder()
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.TextDelta("AB"))),
            decoder.handle("""{"choices":[{"delta":{"content":[{"type":"text","text":"A"},{"type":"text","text":"B"}]}}]}"""),
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.TextDelta("bare"))),
            decoder.handle("""{"choices":[{"delta":{"content":["bare"]}}]}"""),
        )
        // A content part without text contributes nothing.
        assertEquals(
            StreamStep.Ignore,
            decoder.handle("""{"choices":[{"delta":{"content":[{"type":"image_url"}]}}]}"""),
        )
    }

    @Test
    fun usageParsingSupportsDetailsAndDirectReasoningTokens() {
        val withDetails = newDecoder().handle(
            """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"completion_tokens_details":{"reasoning_tokens":2}}}"""
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.UsageUpdated(TokenUsage(10, 5, 15, 2)))),
            withDetails,
        )

        val direct = newDecoder().handle(
            """{"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3,"reasoning_tokens":7}}"""
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.UsageUpdated(TokenUsage(1, 2, 3, 7)))),
            direct,
        )

        assertEquals(StreamStep.Ignore, newDecoder().handle("""{"usage":{}}"""))
    }

    @Test
    fun usageParsingSupportsCachedPromptTokensWithFallback() {
        val details = newDecoder().handle(
            """{"id":"chatcmpl-123456789","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"prompt_tokens_details":{"cached_tokens":4},"prompt_cache_hit_tokens":2}}"""
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.UsageUpdated(TokenUsage(10, 5, 15, null, cachedTokens = 4)))),
            details,
        )

        val fallback = newDecoder().handle(
            """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"prompt_cache_hit_tokens":6}}"""
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.UsageUpdated(TokenUsage(10, 5, 15, null, cachedTokens = 6)))),
            fallback,
        )

        val cachedOnly = newDecoder().handle(
            """{"choices":[],"usage":{"prompt_cache_hit_tokens":7}}"""
        )
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.UsageUpdated(TokenUsage(cachedTokens = 7)))),
            cachedOnly,
        )
    }

    @Test
    fun decoderCapturesResponseIdForTrace() {
        val decoder = newDecoder()
        assertNull(decoder.responseId)
        decoder.handle("""{"choices":[{"delta":{"content":"hi"}}]}""")
        assertNull(decoder.responseId)
        decoder.handle("""{"id":"chatcmpl-123456789","choices":[{"delta":{"content":"!"}}]}""")
        assertEquals("chatcmpl-123456789", decoder.responseId)
        decoder.handle("""{"id":"chatcmpl-second","choices":[{"delta":{"content":"?"}}]}""")
        assertEquals("chatcmpl-123456789", decoder.responseId)
    }

    @Test
    fun emptyMalformedAndUnknownChunksAreIgnored() {
        val decoder = newDecoder()
        assertEquals(StreamStep.Ignore, decoder.handle(""))
        assertEquals(StreamStep.Ignore, decoder.handle("   "))
        assertEquals(StreamStep.Ignore, decoder.handle("not json"))
        assertEquals(StreamStep.Ignore, decoder.handle("""{"choices":[]}"""))
        assertEquals(StreamStep.Ignore, decoder.handle("""{"choices":[{"delta":{}}]}"""))
        // The decoder recovers after malformed frames.
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.TextDelta("ok"))),
            decoder.handle("""{"choices":[{"delta":{"content":"ok"}}]}"""),
        )
        assertEquals(StreamStep.Done(listOf(ChatEvent.Finish(null))), decoder.handle("[DONE]"))
    }

    @Test
    fun errorObjectReturnsTerminalErrorWithoutFinish() {
        val decoder = OpenAIStreamDecoder(listOf("sk-secret-abc"))
        val step = decoder.handle(
            """{"error":{"message":"Incorrect API key provided: sk-secret-abc","type":"authentication_error","code":"invalid_api_key"}}"""
        )
        val events = (step as StreamStep.Done).events
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.AUTH, error.kind)
        assertEquals("Incorrect API key provided: [redacted]", error.detail)
        assertNull(error.httpCode)
        assertFalse(error.retryable)
        assertFalse(error.detail.orEmpty().contains("sk-secret-abc"))
    }

    @Test
    fun errorObjectClassificationsCoverRateLimitAndContextLength() {
        val rateLimit = newDecoder().handle(
            """{"error":{"message":"Rate limit reached","type":"rate_limit_error"}}"""
        )
        assertEquals(
            StreamStep.Done(listOf(ChatEvent.Error(ChatErrorKind.RATE_LIMIT, "Rate limit reached", retryable = true))),
            rateLimit,
        )

        val quota = newDecoder().handle(
            """{"error":{"message":"You exceeded your current quota","type":"insufficient_quota"}}"""
        )
        assertEquals(
            StreamStep.Done(
                listOf(
                    ChatEvent.Error(
                        ChatErrorKind.RATE_LIMIT,
                        "You exceeded your current quota",
                        retryable = false,
                    )
                )
            ),
            quota,
        )

        val context = newDecoder().handle(
            """{"error":{"message":"This model's maximum context length is 8192 tokens","code":"context_length_exceeded"}}"""
        )
        assertEquals(
            StreamStep.Done(
                listOf(
                    ChatEvent.Error(
                        ChatErrorKind.CONTEXT_LENGTH,
                        "This model's maximum context length is 8192 tokens",
                        retryable = false,
                    )
                )
            ),
            context,
        )
    }

    @Test
    fun errorObjectWithNoDetailsUsesGenericUnknownError() {
        assertEquals(
            StreamStep.Done(listOf(ChatEvent.Error(ChatErrorKind.UNKNOWN, "The server returned an error", retryable = false))),
            newDecoder().handle("""{"error":{}}"""),
        )
    }

    @Test
    fun eofWithoutFinishReasonInterruptsButExplicitFinishReasonCompletes() {
        val withContent = newDecoder()
        withContent.handle("""{"choices":[{"delta":{"content":"partial"}}]}""")
        assertEquals(listOf(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)), withContent.eofEvents())
        assertEquals(emptyList<ChatEvent>(), withContent.eofEvents())

        val withFinishReasonOnly = newDecoder()
        assertEquals(
            StreamStep.Ignore,
            withFinishReasonOnly.handle("""{"choices":[{"delta":{},"finish_reason":"length"}]}"""),
        )
        assertEquals("length", withFinishReasonOnly.finishReason)
        assertEquals(listOf(ChatEvent.Finish("length")), withFinishReasonOnly.eofEvents())

        val fresh = newDecoder()
        val emptyEvents = fresh.eofEvents()
        assertEquals(1, emptyEvents.size)
        val error = emptyEvents.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertFalse(error.retryable)

        val malformed = newDecoder()
        malformed.handle("not json")
        val malformedEvents = malformed.eofEvents()
        assertEquals(1, malformedEvents.size)
        assertEquals(ChatErrorKind.UNKNOWN, (malformedEvents.single() as ChatEvent.Error).kind)
    }

    @Test
    fun eofAfterUsageOnlyDoesNotImplyCompletion() {
        val decoder = newDecoder()
        decoder.handle("""{"choices":[],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}""")
        assertEquals(listOf(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)), decoder.eofEvents())
    }

    @Test
    fun eofDuringReasoningAndToolArgumentsNeverEmitsToolCall() {
        val decoder = newDecoder()
        assertEquals(
            StreamStep.Emit(listOf(ChatEvent.ReasoningDelta("thinking"))),
            decoder.handle("""{"choices":[{"delta":{"reasoning_content":"thinking"}}]}"""),
        )
        assertEquals(
            StreamStep.Ignore,
            decoder.handle("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"search","arguments":"{\"q\":"}}]}}]}"""),
        )
        assertEquals(listOf(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)), decoder.eofEvents())
    }

    @Test
    fun nonStreamingResponseParsesMessageReasoningUsageAndFinish() {
        val events = OpenAIResponseDecoder.parse(
            """{"choices":[{"message":{"role":"assistant","reasoning_content":"plan","content":"answer"},"finish_reason":"stop"}],"usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}""",
            emptyList(),
        )
        assertEquals(
            listOf(
                ChatEvent.ReasoningDelta("plan"),
                ChatEvent.TextDelta("answer"),
                ChatEvent.UsageUpdated(TokenUsage(2, 3, 5, null)),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
    }

    @Test
    fun nonStreamingResponseSupportsPartArraysAndDeltaShape() {
        val parts = OpenAIResponseDecoder.parse(
            """{"choices":[{"message":{"role":"assistant","content":[{"type":"text","text":"A"},{"type":"text","text":"B"}]},"finish_reason":"stop"}]}""",
            emptyList(),
        )
        assertEquals(listOf(ChatEvent.TextDelta("AB"), ChatEvent.Finish("stop")), parts)

        val delta = OpenAIResponseDecoder.parse(
            """{"choices":[{"delta":{"content":"streamed"},"finish_reason":null}]}""",
            emptyList(),
        )
        assertEquals(listOf(ChatEvent.TextDelta("streamed"), ChatEvent.Finish(null)), delta)
    }

    @Test
    fun nonStreamingResponseErrorsAndMalformedBodies() {
        val error = OpenAIResponseDecoder.parse(
            """{"error":{"message":"bad key","type":"invalid_api_key"}}""",
            emptyList(),
        )
        assertEquals(
            listOf(ChatEvent.Error(ChatErrorKind.AUTH, "bad key", retryable = false)),
            error,
        )

        val noChoices = OpenAIResponseDecoder.parse("""{"id":"x"}""", emptyList())
        assertEquals(1, noChoices.size)
        val noChoicesError = noChoices.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, noChoicesError.kind)
        assertEquals("The server response contained no choices", noChoicesError.detail)

        val unreadable = OpenAIResponseDecoder.parse("not json", emptyList())
        assertEquals(1, unreadable.size)
        val unreadableError = unreadable.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, unreadableError.kind)
        assertEquals("The server returned an unreadable response", unreadableError.detail)
        assertFalse(unreadableError.retryable)
    }

    @Test
    fun extractTextPartsHandlesScalarsAndObjects() {
        assertEquals("plain", extractTextParts(kotlinx.serialization.json.JsonPrimitive("plain")))
        assertEquals("", extractTextParts(kotlinx.serialization.json.JsonPrimitive(5)))
        assertEquals("", extractTextParts(null))
        assertEquals(
            "A-object",
            extractTextParts(
                kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("A"))
                    add(kotlinx.serialization.json.buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive("-object")) })
                    add(kotlinx.serialization.json.JsonPrimitive(3))
                }
            ),
        )
        assertTrue(
            extractTextParts(kotlinx.serialization.json.buildJsonObject { put("type", kotlinx.serialization.json.JsonPrimitive("text")) }).isEmpty()
        )
    }
}
