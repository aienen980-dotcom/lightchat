package com.lightchat.app.network.gemini

import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiStreamDecoderTest {
    private val secret = "AIza-decoder-secret-123456"
    private val secrets = listOf(secret)

    @Test
    fun thoughtPartsBecomeReasoningAndTextPartsBecomeText() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"plan ","thought":true,"thoughtSignature":"sig"},{"text":"answer"},{"inlineData":{"mimeType":"image/png","data":"abc"}},{"text":""}]}}]}""",
        )
        assertEquals(
            GeminiStreamStep.Emit(
                listOf(ChatEvent.ReasoningDelta("plan "), ChatEvent.TextDelta("answer")),
            ),
            step,
        )
    }

    @Test
    fun onlyCandidateIndexZeroIsUsed() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"candidates":[{"index":1,"content":{"parts":[{"text":"wrong"}]}},{"index":0,"content":{"parts":[{"text":"right"}]}}]}""",
        )
        assertEquals(GeminiStreamStep.Emit(listOf(ChatEvent.TextDelta("right"))), step)
    }

    @Test
    fun firstCandidateIsUsedWhenIndexIsMissing() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"candidates":[{"content":{"parts":[{"text":"first"}]}},{"content":{"parts":[{"text":"second"}]}}]}""",
        )
        assertEquals(GeminiStreamStep.Emit(listOf(ChatEvent.TextDelta("first"))), step)
    }

    @Test
    fun finishReasonAndUsageAreEmittedOnce() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"candidates":[{"index":0,"content":{"parts":[{"text":"done"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":6,"totalTokenCount":13,"thoughtsTokenCount":2}}""",
        )
        assertEquals(
            GeminiStreamStep.Done(
                listOf(
                    ChatEvent.TextDelta("done"),
                    ChatEvent.UsageUpdated(TokenUsage(5, 6, 13, 2)),
                    ChatEvent.Finish("stop"),
                ),
            ),
            step,
        )
        assertEquals(
            GeminiStreamStep.Ignore,
            decoder.handle("""{"candidates":[{"index":0,"content":{"parts":[{"text":"late"}]}}]}"""),
        )
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun usageMetadataIncludesCachedContentTokensAndResponseId() {
        val decoder = GeminiStreamDecoder(secrets)
        assertEquals(
            GeminiStreamStep.Done(
                listOf(
                    ChatEvent.TextDelta("hi"),
                    ChatEvent.UsageUpdated(TokenUsage(5, 6, 13, 2, cachedTokens = 3)),
                    ChatEvent.Finish("stop"),
                ),
            ),
            decoder.handle(
                """{"responseId":"gemini-resp-123456","candidates":[{"index":0,"content":{"parts":[{"text":"hi"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":6,"totalTokenCount":13,"thoughtsTokenCount":2,"cachedContentTokenCount":3}}""",
            ),
        )
        assertEquals("gemini-resp-123456", decoder.responseId)

        val cachedOnly = GeminiStreamDecoder(secrets)
        assertEquals(
            GeminiStreamStep.Ignore,
            cachedOnly.handle("""{"usageMetadata":{"cachedContentTokenCount":4}}"""),
        )
        assertEquals(
            listOf(
                ChatEvent.UsageUpdated(TokenUsage(totalTokens = 0, cachedTokens = 4)),
                ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true),
            ),
            cachedOnly.eofEvents(),
        )
    }

    @Test
    fun usageFallsBackToSumWhenTotalIsMissing() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"candidates":[{"index":0,"content":{"parts":[{"text":"x"}]}}],"usageMetadata":{"promptTokenCount":4,"candidatesTokenCount":7,"thoughtsTokenCount":3}}""",
        )
        assertEquals(GeminiStreamStep.Emit(listOf(ChatEvent.TextDelta("x"))), step)
        assertEquals(
            listOf(
                ChatEvent.UsageUpdated(TokenUsage(4, 7, 14, 3)),
                ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true),
            ),
            decoder.eofEvents(),
        )
    }

    @Test
    fun usageOnlyChunkIsPreservedButDoesNotImplyCompletion() {
        val decoder = GeminiStreamDecoder(secrets)
        assertEquals(
            GeminiStreamStep.Ignore,
            decoder.handle("""{"usageMetadata":{"promptTokenCount":2,"candidatesTokenCount":3}}"""),
        )
        assertEquals(
            listOf(
                ChatEvent.UsageUpdated(TokenUsage(2, 3, 5, null)),
                ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true),
            ),
            decoder.eofEvents(),
        )
    }

    @Test
    fun eofWithoutFinishReasonReportsInterruption() {
        val decoder = GeminiStreamDecoder(secrets)
        assertEquals(
            GeminiStreamStep.Emit(listOf(ChatEvent.TextDelta("partial"))),
            decoder.handle("""{"candidates":[{"index":0,"content":{"parts":[{"text":"partial"}]}}]}"""),
        )
        assertEquals(listOf(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)), decoder.eofEvents())
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun unspecifiedFinishReasonIsNotATerminalReason() {
        val decoder = GeminiStreamDecoder(secrets)
        assertEquals(
            GeminiStreamStep.Emit(listOf(ChatEvent.TextDelta("partial"))),
            decoder.handle("""{"candidates":[{"index":0,"content":{"parts":[{"text":"partial"}]},"finishReason":"FINISH_REASON_UNSPECIFIED"}]}"""),
        )
        assertEquals(listOf(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)), decoder.eofEvents())
    }

    @Test
    fun emptyStreamEndsInSanitizedError() {
        val decoder = GeminiStreamDecoder(secrets)
        val events = decoder.eofEvents()
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertFalse(error.retryable)
        assertNull(error.httpCode)
    }

    @Test
    fun malformedFramesAreIgnored() {
        val decoder = GeminiStreamDecoder(secrets)
        assertEquals(GeminiStreamStep.Ignore, decoder.handle("not json"))
        assertEquals(GeminiStreamStep.Ignore, decoder.handle(""))
        assertEquals(GeminiStreamStep.Ignore, decoder.handle("{}"))
        assertEquals(
            GeminiStreamStep.Emit(listOf(ChatEvent.TextDelta("ok"))),
            decoder.handle("""{"candidates":[{"index":0,"content":{"parts":[{"text":"ok"}]}}]}"""),
        )
        assertEquals(listOf(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)), decoder.eofEvents())
    }

    @Test
    fun doneMarkerFinishesStream() {
        val decoder = GeminiStreamDecoder(secrets)
        decoder.handle("""{"candidates":[{"index":0,"content":{"parts":[{"text":"x"}]}}]}""")
        assertEquals(GeminiStreamStep.Done(listOf(ChatEvent.Finish(null))), decoder.handle("[DONE]"))
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun blockedPromptProducesSanitizedInvalidRequest() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"promptFeedback":{"blockReason":"SAFETY","blockReasonMessage":"blocked for $secret"}}""",
        )
        val events = (step as GeminiStreamStep.Done).events
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertFalse(error.retryable)
        assertNull(error.httpCode)
        assertTrue(error.detail!!.contains("SAFETY"))
        assertTrue(error.detail!!.contains("[redacted]"))
        assertFalse(error.detail!!.contains(secret))
        assertEquals(
            GeminiStreamStep.Ignore,
            decoder.handle("""{"candidates":[{"index":0,"content":{"parts":[{"text":"late"}]}}]}"""),
        )
    }

    @Test
    fun blockedPromptWithoutMessageStillReportsReason() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle("""{"promptFeedback":{"blockReason":"OTHER"}}""")
        val error = (step as GeminiStreamStep.Done).events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertTrue(error.detail!!.contains("OTHER"))
    }

    @Test
    fun nestedErrorMapsHttpCodeAndRedactsSecret() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"error":{"code":500,"message":"Internal failure for $secret","status":"INTERNAL"}}""",
        )
        val error = (step as GeminiStreamStep.Done).events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.SERVER, error.kind)
        assertEquals(500, error.httpCode)
        assertTrue(error.retryable)
        assertTrue(error.detail!!.contains("[redacted]"))
        assertFalse(error.detail!!.contains(secret))
    }

    @Test
    fun nestedErrorUsesStatusWhenNumericCodeIsMissing() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"error":{"message":"API key not valid: $secret","status":"UNAUTHENTICATED"}}""",
        )
        val error = (step as GeminiStreamStep.Done).events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.AUTH, error.kind)
        assertEquals(401, error.httpCode)
        assertFalse(error.retryable)
        assertFalse(error.detail!!.contains(secret))
    }

    @Test
    fun nestedErrorWithHttp400AndInvalidKeyMessageMapsToAuth() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle(
            """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT"}}""",
        )
        val error = (step as GeminiStreamStep.Done).events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.AUTH, error.kind)
        assertEquals(400, error.httpCode)
        assertFalse(error.retryable)
    }

    @Test
    fun nestedErrorWithoutCodeOrStatusFallsBackToStreamMapping() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle("""{"error":{"message":"Rate limit exceeded"}}""")
        val error = (step as GeminiStreamStep.Done).events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.RATE_LIMIT, error.kind)
        assertNull(error.httpCode)
        assertTrue(error.retryable)
    }

    @Test
    fun finishReasonMappingCoversGeminiValues() {
        assertEquals("stop", mapGeminiFinishReason("STOP"))
        assertEquals("length", mapGeminiFinishReason("MAX_TOKENS"))
        assertEquals("content_filter", mapGeminiFinishReason("SAFETY"))
        assertEquals("content_filter", mapGeminiFinishReason("RECITATION"))
        assertEquals("content_filter", mapGeminiFinishReason("BLOCKLIST"))
        assertEquals("content_filter", mapGeminiFinishReason("PROHIBITED_CONTENT"))
        assertEquals("content_filter", mapGeminiFinishReason("SPII"))
        assertEquals("tool_use", mapGeminiFinishReason("MALFORMED_FUNCTION_CALL"))
        assertEquals("tool_use", mapGeminiFinishReason("UNEXPECTED_TOOL_CALL"))
        assertEquals("OTHER", mapGeminiFinishReason("OTHER"))
        assertNull(mapGeminiFinishReason(null))
        assertNull(mapGeminiFinishReason("  "))
    }

    @Test
    fun finishReasonIsMappedInDoneEvents() {
        val decoder = GeminiStreamDecoder(secrets)
        val step = decoder.handle("""{"candidates":[{"index":0,"finishReason":"MAX_TOKENS"}]}""")
        assertEquals(GeminiStreamStep.Done(listOf(ChatEvent.Finish("length"))), step)
    }

    @Test
    fun usageMetadataWithoutCountsIsIgnored() {
        val decoder = GeminiStreamDecoder(secrets)
        assertEquals(GeminiStreamStep.Ignore, decoder.handle("""{"usageMetadata":{}}"""))
        val events = decoder.eofEvents()
        assertEquals(1, events.size)
        assertTrue(events.single() is ChatEvent.Error)
    }
}
