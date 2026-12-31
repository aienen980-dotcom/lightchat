package com.lightchat.app.data.db

import com.lightchat.app.model.TokenUsage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonCodecTest {

    @Test
    fun `empty headers encode as an empty json object`() {
        assertEquals("{}", JsonCodec.encodeHeaders(emptyMap()))
    }

    @Test
    fun `headers round trip including json special characters`() {
        val headers = mapOf(
            "X-Title" to "LightChat \"quoted\" \\ 中文\nline",
            "X-Api-Version" to "2024-01-01",
            "Authorization" to "Bearer custom",
        )
        val encoded = JsonCodec.encodeHeaders(headers)
        val decoded = Json.parseToJsonElement(encoded) as JsonObject
        assertEquals(setOf("X-Title", "X-Api-Version", "Authorization"), decoded.keys)
        assertEquals("Bearer custom", (decoded["Authorization"] as JsonPrimitive).content)
        assertEquals(headers, JsonCodec.decodeHeaders(encoded))
    }

    @Test
    fun `header encoding is deterministic and drops blank names`() {
        val first = JsonCodec.encodeHeaders(mapOf("B" to "2", "A" to "1", "   " to "ignored"))
        val second = JsonCodec.encodeHeaders(mapOf("A" to "1", "B" to "2"))
        assertEquals("""{"A":"1","B":"2"}""", first)
        assertEquals(first, second)
    }

    @Test
    fun `decode headers tolerates malformed or non object json`() {
        assertEquals(emptyMap<String, String>(), JsonCodec.decodeHeaders(null))
        assertEquals(emptyMap<String, String>(), JsonCodec.decodeHeaders(""))
        assertEquals(emptyMap<String, String>(), JsonCodec.decodeHeaders("   "))
        assertEquals(emptyMap<String, String>(), JsonCodec.decodeHeaders("not json"))
        assertEquals(emptyMap<String, String>(), JsonCodec.decodeHeaders("[]"))
        assertEquals(emptyMap<String, String>(), JsonCodec.decodeHeaders("\"text\""))
        assertEquals(emptyMap<String, String>(), JsonCodec.decodeHeaders("{}"))
    }

    @Test
    fun `decode headers skips nested null and blank entries and coerces primitives`() {
        val decoded = JsonCodec.decodeHeaders(
            """{"X-Text":"ok","X-Number":42,"X-Bool":true,"X-Null":null,"X-Object":{"a":1},"X-Array":[1],"":"blank-name","   ":"blank-name"}""",
        )
        assertEquals(
            mapOf("X-Text" to "ok", "X-Number" to "42", "X-Bool" to "true"),
            decoded,
        )
    }

    @Test
    fun `null and all null usage are stored as sql null`() {
        assertNull(JsonCodec.encodeUsage(null))
        assertNull(JsonCodec.encodeUsage(TokenUsage()))
    }

    @Test
    fun `usage round trips through json`() {
        val usage = TokenUsage(
            promptTokens = 10,
            completionTokens = 20,
            totalTokens = 30,
            reasoningTokens = 5,
        )
        val encoded = JsonCodec.encodeUsage(usage)!!
        assertEquals(usage, JsonCodec.decodeUsage(encoded))
        assertTrue(encoded.contains("\"promptTokens\":10"))
    }

    @Test
    fun `partial usage only stores present counters`() {
        val usage = TokenUsage(completionTokens = 7)
        val encoded = JsonCodec.encodeUsage(usage)!!
        assertEquals("""{"completionTokens":7}""", encoded)
        assertEquals(usage, JsonCodec.decodeUsage(encoded))
    }

    @Test
    fun `usage decoding accepts snake_case keys`() {
        val decoded = JsonCodec.decodeUsage(
            """{"prompt_tokens":11,"completion_tokens":22,"total_tokens":33,"reasoning_tokens":4}""",
        )
        assertEquals(TokenUsage(11, 22, 33, 4), decoded)
    }

    @Test
    fun `usage decoding ignores unknown keys and malformed values`() {
        assertEquals(
            TokenUsage(promptTokens = 3),
            JsonCodec.decodeUsage("""{"promptTokens":3,"extra":"x","completionTokens":"oops"}"""),
        )
        assertNull(JsonCodec.decodeUsage("{}"))
        assertNull(JsonCodec.decodeUsage("[]"))
        assertNull(JsonCodec.decodeUsage("not json"))
        assertNull(JsonCodec.decodeUsage(null))
        assertNull(JsonCodec.decodeUsage(""))
    }

    @Test
    fun `attachment ids encode deterministically and drop blanks and duplicates`() {
        val encoded = JsonCodec.encodeAttachmentIds(listOf(" a ", "b", "", "a", "  "))
        assertEquals("""["a","b"]""", encoded)
        assertEquals(emptyList<String>(), JsonCodec.decodeAttachmentIds(JsonCodec.encodeAttachmentIds(emptyList())))
    }

    @Test
    fun `attachment ids decoding is tolerant of bad values`() {
        assertNull(JsonCodec.decodeUsage(null))
        assertEquals(emptyList<String>(), JsonCodec.decodeAttachmentIds(null))
        assertEquals(emptyList<String>(), JsonCodec.decodeAttachmentIds(""))
        assertEquals(emptyList<String>(), JsonCodec.decodeAttachmentIds("not json"))
        assertEquals(emptyList<String>(), JsonCodec.decodeAttachmentIds("{}"))
        assertEquals(listOf("a", "b"), JsonCodec.decodeAttachmentIds("""["a",1,null,""," b ","a"]"""))
    }

    @Test
    fun `usage latency and request metrics round trip`() {
        val usage = TokenUsage(
            promptTokens = 12,
            completionTokens = 3,
            totalTokens = 15,
            firstSseMs = 120,
            firstTokenMs = 340,
            renderLatencyMs = 16,
            dnsMs = 12,
            connectMs = 34,
            tlsMs = 56,
            requestBodyMs = 7,
            responseHeadersMs = 1200,
            toolsEnabled = true,
            searchAttempted = true,
            hasImages = true,
            protocol = "OPENAI_CHAT_COMPLETIONS",
        )
        val encoded = JsonCodec.encodeUsage(usage)!!
        assertEquals(usage, JsonCodec.decodeUsage(encoded))
        assertTrue(encoded.contains("\"firstSseMs\":120"))
        assertTrue(encoded.contains("\"dnsMs\":12"))
        assertTrue(encoded.contains("\"responseHeadersMs\":1200"))
        assertTrue(encoded.contains("\"toolsEnabled\":true"))
        assertTrue(encoded.contains("\"protocol\":\"OPENAI_CHAT_COMPLETIONS\""))
    }

    @Test
    fun `metrics only usage is preserved`() {
        val usage = TokenUsage(firstSseMs = 5, tlsMs = 9, hasImages = false)
        val encoded = JsonCodec.encodeUsage(usage)!!
        assertEquals(usage, JsonCodec.decodeUsage(encoded))
        assertTrue(encoded.contains("\"hasImages\":false"))
    }

    @Test
    fun `usage v036 protocol latency fields round trip`() {
        val usage = TokenUsage(
            promptTokens = 100,
            completionTokens = 20,
            totalTokens = 120,
            cachedTokens = 64,
            channel = "openai-chat",
            sessionFingerprint = "a1b2c3d4e5f6",
            responseIdPrefix = "resp_123",
            upstreamMs = 1234,
            estimatedPromptTokens = 110,
            promptDeltaTokens = -10,
            promptDeltaPercent = -9.09,
        )
        val encoded = JsonCodec.encodeUsage(usage)!!
        assertEquals(usage, JsonCodec.decodeUsage(encoded))
        assertTrue(encoded.contains("\"cachedTokens\":64"))
        assertTrue(encoded.contains("\"sessionFingerprint\":\"a1b2c3d4e5f6\""))
        assertTrue(encoded.contains("\"upstreamMs\":1234"))
        assertTrue(encoded.contains("\"promptDeltaPercent\":-9.09"))
    }

    @Test
    fun `separate new usage fields are emitted independently`() {
        val usage = TokenUsage(cachedTokens = 5, responseIdPrefix = "abc", promptDeltaPercent = 12.5)
        val encoded = JsonCodec.encodeUsage(usage)!!
        assertEquals(usage, JsonCodec.decodeUsage(encoded))
        assertTrue(encoded.contains("\"cachedTokens\":5"))
        assertTrue(encoded.contains("\"responseIdPrefix\":\"abc\""))
        assertTrue(encoded.contains("\"promptDeltaPercent\":12.5"))
        assertTrue(!encoded.contains("channel"))
        assertTrue(!encoded.contains("upstreamMs"))
    }

    @Test
    fun `usage decoding accepts snake_case v036 keys`() {
        val decoded = JsonCodec.decodeUsage(
            """{"cached_tokens":9,"channel":"gemini","session_fingerprint":"abcd","response_id_prefix":"gem_1234","upstream_ms":42,"estimated_prompt_tokens":30,"prompt_delta_tokens":3,"prompt_delta_percent":2.5}""",
        )
        assertEquals(
            TokenUsage(
                cachedTokens = 9,
                channel = "gemini",
                sessionFingerprint = "abcd",
                responseIdPrefix = "gem_1234",
                upstreamMs = 42,
                estimatedPromptTokens = 30,
                promptDeltaTokens = 3,
                promptDeltaPercent = 2.5,
            ),
            decoded,
        )
    }
}
