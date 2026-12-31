package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeSessionTest {
    private fun profile(headers: Map<String, String> = emptyMap()) = ApiProfile(
        id = "p1",
        name = "Gateway",
        protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS,
        baseUrl = "https://opencode.ai/inference/go",
        apiKey = "k",
        hasApiKey = true,
        customHeaders = headers,
    )

    @Test
    fun attachesSessionOnlyToOpenCodeGatewayUrls() {
        assertTrue(OpenCodeSession.needsSession("https://opencode.ai/inference/go/v1".toHttpUrl()))
        assertTrue(OpenCodeSession.needsSession("https://api.opencode.ai/zen/go/v1".toHttpUrl()))
        assertTrue(OpenCodeSession.needsSession("https://proxy.example/inference/go/v1".toHttpUrl()))
        assertFalse(OpenCodeSession.needsSession("https://api.openai.com/v1".toHttpUrl()))
        assertFalse(OpenCodeSession.needsSession("https://opencode.example.com/v1".toHttpUrl()))
    }

    @Test
    fun usesConversationIdAsSessionValue() {
        val url = "https://opencode.ai/inference/go/v1/chat/completions".toHttpUrl()
        val builder = Request.Builder().url(url)
        OpenCodeSession.apply(builder, url, profile(), "conv-123")
        val request = builder.build()
        assertEquals("conv-123", request.header("x-opencode-session"))
        assertEquals("conv-123", request.header("x-session-id"))
    }

    @Test
    fun customHeaderWinsAndCaseDoesNotMatter() {
        val url = "https://opencode.ai/inference/go/v1/chat/completions".toHttpUrl()
        val builder = Request.Builder().url(url).header("X-OpenCode-Session", "custom")
        OpenCodeSession.apply(builder, url, profile(mapOf("X-OpenCode-Session" to "custom")), "conv-123")
        val request = builder.build()
        assertEquals("custom", request.header("x-opencode-session"))
        assertEquals("conv-123", request.header("x-session-id"))
    }

    @Test
    fun nonOpenCodeHostGetsNoHeader() {
        val url = "https://api.openai.com/v1/chat/completions".toHttpUrl()
        val builder = Request.Builder().url(url)
        OpenCodeSession.apply(builder, url, profile(), "conv-123")
        val request = builder.build()
        assertNull(request.header("x-opencode-session"))
        assertEquals("conv-123", request.header("x-session-id"))
    }

    @Test
    fun nonOpenCodeHostWithoutConversationGetsNoSessionHeader() {
        val url = "https://api.openai.com/v1/chat/completions".toHttpUrl()
        val builder = Request.Builder().url(url)
        OpenCodeSession.apply(builder, url, profile(), null)
        assertNull(builder.build().header("x-session-id"))
    }

    @Test
    fun customUniversalSessionHeaderWinsAndCaseDoesNotMatter() {
        val url = "https://api.openai.com/v1/chat/completions".toHttpUrl()
        val builder = Request.Builder().url(url)
        OpenCodeSession.apply(
            builder,
            url,
            profile(mapOf("X-Session-Id" to "custom-universal")),
            "conv-123",
        )
        val request = builder.build()
        assertEquals("custom-universal", request.header("x-session-id"))
        assertNull(request.header("x-opencode-session"))
    }

    @Test
    fun gatewayWithoutConversationSetsOnlyOpenCodeSession() {
        val url = "https://opencode.ai/inference/go/v1/chat/completions".toHttpUrl()
        val builder = Request.Builder().url(url)
        OpenCodeSession.apply(builder, url, profile(), null)
        val request = builder.build()
        assertTrue(request.header("x-opencode-session")!!.isNotBlank())
        assertNull(request.header("x-session-id"))
    }
}
