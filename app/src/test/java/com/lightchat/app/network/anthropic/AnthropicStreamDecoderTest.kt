package com.lightchat.app.network.anthropic

import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicStreamDecoderTest {

    private fun newDecoder(vararg secrets: String): AnthropicStreamDecoder =
        AnthropicStreamDecoder(secrets.toList())

    private fun errorFrom(json: String, vararg secrets: String): ChatEvent.Error {
        val step = AnthropicStreamDecoder(secrets.toList()).handle("error", json)
        return (step as AnthropicStreamStep.Done).events.single() as ChatEvent.Error
    }

    @Test
    fun textAndThinkingDeltasAreEmittedAndSignatureDeltasIgnored() {
        val decoder = newDecoder()
        assertEquals(
            AnthropicStreamStep.Emit(listOf(ChatEvent.TextDelta("Hel"))),
            decoder.handle(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Emit(listOf(ChatEvent.TextDelta("lo"))),
            decoder.handle(
                null,
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"lo"}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Emit(listOf(ChatEvent.ReasoningDelta("why"))),
            decoder.handle(
                "content_block_delta",
                """{"delta":{"type":"thinking_delta","thinking":"why"}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "content_block_delta",
                """{"type":"content_block_delta","delta":{"type":"signature_delta","signature":"sig"}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "content_block_delta",
                """{"type":"content_block_delta","delta":{"type":"input_json_delta","partial_json":"{}"}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "content_block_delta",
                """{"type":"content_block_delta","delta":{"type":"text_delta","text":""}}""",
            ),
        )
    }

    @Test
    fun contentBlockStartEmitsInitialTextAndThinking() {
        val decoder = newDecoder()
        assertEquals(
            AnthropicStreamStep.Emit(listOf(ChatEvent.TextDelta("Hello"))),
            decoder.handle(
                "content_block_start",
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Hello"}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Emit(listOf(ChatEvent.ReasoningDelta("hmm"))),
            decoder.handle(
                "content_block_start",
                """{"type":"content_block_start","index":1,"content_block":{"type":"thinking","thinking":"hmm","signature":""}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "content_block_start",
                """{"type":"content_block_start","index":2,"content_block":{"type":"text","text":""}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "content_block_start",
                """{"type":"content_block_start","index":3,"content_block":{"type":"tool_use","id":"t1","name":"x"}}""",
            ),
        )
    }

    @Test
    fun messageStopEmitsFinalUsageThenFinishExactlyOnce() {
        val decoder = newDecoder()
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "message_start",
                """{"type":"message_start","message":{"id":"msg_1","type":"message","content":[],"usage":{"input_tokens":10,"output_tokens":1}}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "message_delta",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":5}}""",
            ),
        )
        assertEquals("stop", decoder.finishReason)
        assertEquals(
            AnthropicStreamStep.Done(
                listOf(
                    ChatEvent.UsageUpdated(TokenUsage(10, 5, 15, null)),
                    ChatEvent.Finish("stop"),
                )
            ),
            decoder.handle("message_stop", """{"type":"message_stop"}"""),
        )
        // Terminal: a repeated stop, late deltas, and EOF must not emit anything else.
        assertEquals(AnthropicStreamStep.Ignore, decoder.handle("message_stop", """{"type":"message_stop"}"""))
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "message_delta",
                """{"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":99}}""",
            ),
        )
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun messageStartParsesCacheReadTokensAndKeepsPromptInputBehavior() {
        val decoder = newDecoder()
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "message_start",
                """{"type":"message_start","message":{"id":"msg_anthropic_123456","type":"message","role":"assistant","content":[],"usage":{"input_tokens":10,"cache_read_input_tokens":6,"output_tokens":1}}}""",
            ),
        )
        assertEquals("msg_anthropic_123456", decoder.responseId)
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "message_delta",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Done(
                listOf(
                    ChatEvent.UsageUpdated(TokenUsage(10, 5, 15, null, cachedTokens = 6)),
                    ChatEvent.Finish("stop"),
                ),
            ),
            decoder.handle("message_stop", """{"type":"message_stop"}"""),
        )
    }

    @Test
    fun messageStartAcceptsRootLevelUsageAndMessageStopWithoutUsageEmitsOnlyFinish() {
        val decoder = newDecoder()
        decoder.handle(
            "message_start",
            """{"type":"message_start","usage":{"input_tokens":4},"message":{"content":[]}}""",
        )
        decoder.handle(
            "message_delta",
            """{"type":"message_delta","stop_reason":"refusal","usage":{"output_tokens":2}}""",
        )
        assertEquals(
            AnthropicStreamStep.Done(
                listOf(
                    ChatEvent.UsageUpdated(TokenUsage(4, 2, 6, null)),
                    ChatEvent.Finish("refusal"),
                )
            ),
            decoder.handle("message_stop", """{"type":"message_stop"}"""),
        )

        val noUsage = newDecoder()
        assertEquals(
            AnthropicStreamStep.Done(listOf(ChatEvent.Finish(null))),
            noUsage.handle("message_stop", """{"type":"message_stop"}"""),
        )
    }

    @Test
    fun onlyInputTokensAvailableStillProducesUsageWithTotal() {
        val decoder = newDecoder()
        decoder.handle(
            "message_start",
            """{"type":"message_start","message":{"usage":{"input_tokens":6}}}""",
        )
        assertEquals(
            AnthropicStreamStep.Done(
                listOf(
                    ChatEvent.UsageUpdated(TokenUsage(6, null, 6, null)),
                    ChatEvent.Finish(null),
                )
            ),
            decoder.handle("message_stop", """{"type":"message_stop"}"""),
        )
    }

    @Test
    fun messageStartCapturesStopReasonIfAlreadySet() {
        val decoder = newDecoder()
        decoder.handle(
            "message_start",
            """{"type":"message_start","message":{"stop_reason":"end_turn","usage":{"input_tokens":1}}}""",
        )
        assertEquals(
            AnthropicStreamStep.Done(
                listOf(
                    ChatEvent.UsageUpdated(TokenUsage(1, null, 1, null)),
                    ChatEvent.Finish("stop"),
                )
            ),
            decoder.handle("message_stop", """{"type":"message_stop"}"""),
        )
    }

    @Test
    fun stopReasonsAreMapped() {
        assertEquals("stop", mapAnthropicStopReason("end_turn"))
        assertEquals("stop", mapAnthropicStopReason("stop_sequence"))
        assertEquals("length", mapAnthropicStopReason("max_tokens"))
        assertEquals("tool_use", mapAnthropicStopReason("tool_use"))
        assertEquals("refusal", mapAnthropicStopReason("refusal"))
        assertEquals("pause_turn", mapAnthropicStopReason("pause_turn"))
        assertEquals("custom_reason", mapAnthropicStopReason("custom_reason"))
        assertNull(mapAnthropicStopReason(null))
        assertNull(mapAnthropicStopReason("   "))
    }

    @Test
    fun errorEventIsRedactedClassifiedAndTerminal() {
        val decoder = newDecoder("my-secret-key")
        val step = decoder.handle(
            "error",
            """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded with my-secret-key and sk-ant-leaked-123456"}}""",
        )
        val events = (step as AnthropicStreamStep.Done).events
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.SERVER, error.kind)
        assertTrue(error.retryable)
        assertNull(error.httpCode)
        val detail = error.detail.orEmpty()
        assertFalse(detail.contains("my-secret-key"))
        assertFalse(detail.contains("sk-ant-leaked-123456"))
        assertTrue(detail.contains("[redacted]"))
        assertEquals(AnthropicStreamStep.Ignore, decoder.handle("message_stop", """{"type":"message_stop"}"""))
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun errorClassificationUsesTypeAndMessage() {
        assertEquals(
            ChatErrorKind.AUTH,
            errorFrom("""{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}""").kind,
        )
        assertEquals(
            ChatErrorKind.RATE_LIMIT,
            errorFrom("""{"type":"error","error":{"type":"rate_limit_error","message":"rate limit exceeded"}}""").kind,
        )
        assertEquals(
            ChatErrorKind.INVALID_REQUEST,
            errorFrom("""{"type":"error","error":{"type":"invalid_request_error","message":"max_tokens: must be greater than 0"}}""").kind,
        )
    }

    @Test
    fun errorWithoutErrorObjectUsesSanitizedTopLevelMessage() {
        val error = errorFrom(
            """{"type":"error","message":"Upstream said bad key my-secret-key"}""",
            "my-secret-key",
        )
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertEquals("Upstream said bad key [redacted]", error.detail)
        assertFalse(error.retryable)
    }

    @Test
    fun malformedErrorEventStillTerminatesWithGenericError() {
        val step = newDecoder().handle("error", "not json")
        val events = (step as AnthropicStreamStep.Done).events
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertEquals("The server returned an error", error.detail)
        assertFalse(error.retryable)
    }

    @Test
    fun malformedAndUnrelatedFramesAreIgnoredUntilValidData() {
        val decoder = newDecoder()
        assertEquals(AnthropicStreamStep.Ignore, decoder.handle("message_start", "not json"))
        assertEquals(AnthropicStreamStep.Ignore, decoder.handle(null, "   "))
        assertEquals(AnthropicStreamStep.Ignore, decoder.handle("ping", """{"type":"ping"}"""))
        assertEquals(AnthropicStreamStep.Ignore, decoder.handle(null, """{"unrelated":true}"""))
        val eof = decoder.eofEvents()
        assertEquals(1, eof.size)
        val error = eof.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertEquals("The server returned an empty or unreadable response", error.detail)
        assertFalse(error.retryable)
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun eofWithoutStopReasonPreservesKnownUsageButReportsInterruption() {
        val decoder = newDecoder()
        assertEquals(
            AnthropicStreamStep.Ignore,
            decoder.handle(
                "message_start",
                """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Emit(listOf(ChatEvent.TextDelta("partial"))),
            decoder.handle(
                null,
                """{"type":"content_block_delta","delta":{"type":"text_delta","text":"partial"}}""",
            ),
        )
        assertEquals(
            listOf(ChatEvent.UsageUpdated(TokenUsage(3, null, 3, null)), ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            decoder.eofEvents(),
        )
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun messageDeltaBeforeEofCarriesMappedFinishReason() {
        val decoder = newDecoder()
        decoder.handle(
            "message_delta",
            """{"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":7}}""",
        )
        assertEquals(
            listOf(ChatEvent.UsageUpdated(TokenUsage(null, 7, 7, null)), ChatEvent.Finish("length")),
            decoder.eofEvents(),
        )
    }

    @Test
    fun eventFieldSuppliesTypeWhenJsonTypeIsMissing() {
        val decoder = newDecoder()
        assertEquals(
            AnthropicStreamStep.Emit(listOf(ChatEvent.TextDelta("x"))),
            decoder.handle(
                "content_block_delta",
                """{"delta":{"type":"text_delta","text":"x"}}""",
            ),
        )
        assertEquals(
            AnthropicStreamStep.Done(listOf(ChatEvent.Finish(null))),
            decoder.handle("message_stop", ""),
        )
    }

    @Test
    fun nonStreamingResponseParsesContentUsageAndStopReason() {
        val events = AnthropicResponseDecoder.parse(
            """{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"thinking","thinking":"why"},{"type":"text","text":"plain answer"}],"model":"claude-sonnet-4-5","stop_reason":"max_tokens","stop_sequence":null,"usage":{"input_tokens":4,"output_tokens":6}}""",
            emptyList(),
        )
        assertEquals(
            listOf(
                ChatEvent.ReasoningDelta("why"),
                ChatEvent.TextDelta("plain answer"),
                ChatEvent.UsageUpdated(TokenUsage(4, 6, 10, null)),
                ChatEvent.Finish("length"),
            ),
            events,
        )
    }

    @Test
    fun nonStreamingResponseRejectsErrorsAndMalformedBodies() {
        val errorEvents = AnthropicResponseDecoder.parse(
            """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""",
            emptyList(),
        )
        val error = errorEvents.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.SERVER, error.kind)
        assertTrue(error.retryable)

        val malformed = AnthropicResponseDecoder.parse("not json", emptyList()).single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, malformed.kind)
        assertEquals("The server returned an unreadable response", malformed.detail)

        val missingContent = AnthropicResponseDecoder.parse("{}", emptyList()).single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, missingContent.kind)
        assertEquals("The server returned an unreadable response", missingContent.detail)
    }
}
