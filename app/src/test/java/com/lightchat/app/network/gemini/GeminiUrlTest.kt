package com.lightchat.app.network.gemini

import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ModelClientException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GeminiUrlTest {
    private val host = "https://generativelanguage.googleapis.com"

    @Test
    fun bareHostGetsV1Beta() {
        assertEquals("$host/v1beta", GeminiUrl.normalizeBase(host, false).toString())
        assertEquals("$host/v1beta", GeminiUrl.normalizeBase("$host/", false).toString())
        assertEquals("$host/v1beta", GeminiUrl.normalizeBase("  $host  ", false).toString())
    }

    @Test
    fun existingVersionIsPreserved() {
        assertEquals("$host/v1beta", GeminiUrl.normalizeBase("$host/v1beta", false).toString())
        assertEquals("$host/v1", GeminiUrl.normalizeBase("$host/v1/", false).toString())
        assertEquals("$host/v1alpha", GeminiUrl.normalizeBase("$host/v1alpha", false).toString())
    }

    @Test
    fun modelsSuffixIsRemoved() {
        assertEquals("$host/v1beta", GeminiUrl.normalizeBase("$host/v1beta/models", false).toString())
        assertEquals("$host/v1beta", GeminiUrl.normalizeBase("$host/v1beta/models/", false).toString())
        assertEquals(
            "$host/v1beta",
            GeminiUrl.normalizeBase("$host/v1beta/models/gemini-2.0-flash", false).toString(),
        )
    }

    @Test
    fun pastedModelEndpointsAreStripped() {
        assertEquals(
            "$host/v1beta",
            GeminiUrl.normalizeBase(
                "$host/v1beta/models/gemini-2.0-flash:generateContent",
                false,
            ).toString(),
        )
        assertEquals(
            "$host/v1beta",
            GeminiUrl.normalizeBase(
                "$host/v1beta/models/gemini-2.0-flash:streamGenerateContent?alt=sse",
                false,
            ).toString(),
        )
        assertEquals(
            "$host/v1beta",
            GeminiUrl.normalizeBase("$host/models/gemini-2.0-flash:generateContent", false).toString(),
        )
        assertEquals(
            "$host/v1",
            GeminiUrl.normalizeBase("$host/v1/models/gemini-2.0-flash:generateContent", false).toString(),
        )
    }

    @Test
    fun customProxyPrefixIsPreserved() {
        assertEquals(
            "https://proxy.example.com/google/v1beta",
            GeminiUrl.normalizeBase("https://proxy.example.com/google", false).toString(),
        )
        assertEquals(
            "https://proxy.example.com/google/v1beta",
            GeminiUrl.normalizeBase("https://proxy.example.com/google/v1beta", false).toString(),
        )
        assertEquals(
            "https://proxy.example.com/google/v1beta",
            GeminiUrl.normalizeBase(
                "https://proxy.example.com/google/v1beta/models/gemini-2.0-flash:generateContent",
                false,
            ).toString(),
        )
        assertEquals(
            "https://proxy.example.com/google/v1beta",
            GeminiUrl.normalizeBase("https://proxy.example.com/google/v1beta/models", false).toString(),
        )
    }

    @Test
    fun queryAndFragmentAreDropped() {
        val normalized = GeminiUrl.normalizeBase("$host/v1beta?key=AIza-secret&alt=json#frag", false)
        assertEquals("$host/v1beta", normalized.toString())
        assertFalse(normalized.toString().contains("AIza"))
        assertFalse(normalized.toString().contains("key="))
    }

    @Test
    fun streamUrlEncodesModelAndNeverCarriesKey() {
        val url = GeminiUrl.streamUrl(host, false, "models/gemini-2.0-flash")
        assertEquals(
            "$host/v1beta/models/gemini-2.0-flash:streamGenerateContent?alt=sse",
            url.toString(),
        )
        assertFalse(url.toString().contains("key="))
        assertFalse(url.toString().contains("AIza"))
    }

    @Test
    fun streamUrlEncodesSpacesInModelId() {
        val url = GeminiUrl.streamUrl(host, false, "gemini 2.0 flash")
        assertEquals(
            "$host/v1beta/models/gemini%202.0%20flash:streamGenerateContent?alt=sse",
            url.toString(),
        )
    }

    @Test
    fun streamUrlPreservesProxyPrefix() {
        val url = GeminiUrl.streamUrl(
            "https://proxy.example.com/google/v1beta",
            false,
            "gemini-2.0-flash",
        )
        assertEquals(
            "https://proxy.example.com/google/v1beta/models/gemini-2.0-flash:streamGenerateContent?alt=sse",
            url.toString(),
        )
    }

    @Test
    fun modelsUrlUsesPageSizeAndOptionalToken() {
        assertEquals("$host/v1beta/models?pageSize=1000", GeminiUrl.modelsUrl(host, false, null).toString())
        assertEquals("$host/v1beta/models?pageSize=1000", GeminiUrl.modelsUrl(host, false, "").toString())
        assertEquals(
            "$host/v1beta/models?pageSize=1000&pageToken=abc",
            GeminiUrl.modelsUrl(host, false, "abc").toString(),
        )
        assertFalse(GeminiUrl.modelsUrl(host, false, "abc").toString().contains("key="))
    }

    @Test
    fun emptyModelIdIsRejected() {
        try {
            GeminiUrl.streamUrl(host, false, "   ")
            throw AssertionError("Expected ModelClientException")
        } catch (failure: ModelClientException) {
            assertEquals(ChatErrorKind.INVALID_REQUEST, failure.kind)
            assertFalse(failure.retryable)
        }
    }

    @Test
    fun insecureHttpRequiresOptIn() {
        try {
            GeminiUrl.normalizeBase("http://localhost:8080", false)
            throw AssertionError("Expected ModelClientException")
        } catch (failure: ModelClientException) {
            assertEquals(ChatErrorKind.INVALID_REQUEST, failure.kind)
        }
        assertEquals(
            "http://localhost:8080/v1beta",
            GeminiUrl.normalizeBase("http://localhost:8080", true).toString(),
        )
    }

    @Test
    fun userInfoIsRejected() {
        try {
            GeminiUrl.normalizeBase("https://user:pass@generativelanguage.googleapis.com", false)
            throw AssertionError("Expected ModelClientException")
        } catch (failure: ModelClientException) {
            assertEquals(ChatErrorKind.INVALID_REQUEST, failure.kind)
            assertFalse(failure.message.orEmpty().contains("user:pass"))
        }
    }

    @Test
    fun invalidBaseUrlIsRejected() {
        try {
            GeminiUrl.normalizeBase("not a url", false)
            throw AssertionError("Expected ModelClientException")
        } catch (failure: ModelClientException) {
            assertEquals(ChatErrorKind.INVALID_REQUEST, failure.kind)
        }
    }
}
