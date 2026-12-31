package com.lightchat.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointUrlTest {

    private fun expectInvalid(block: () -> Unit): ModelClientException {
        try {
            block()
        } catch (failure: ModelClientException) {
            assertEquals(ChatErrorKind.INVALID_REQUEST, failure.kind)
            return failure
        }
        throw AssertionError("Expected ModelClientException")
    }

    @Test
    fun resolvesChatAndModelsForVersionedBase() {
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            EndpointUrl.resolve("https://api.example.com/v1", false, EndpointUrl.CHAT_COMPLETIONS_PATH).toString(),
        )
        assertEquals(
            "https://api.example.com/v1/models",
            EndpointUrl.resolve("https://api.example.com/v1", false, EndpointUrl.MODELS_PATH).toString(),
        )
    }

    @Test
    fun baseWithoutVersionOrWithTrailingSlashesIsNormalized() {
        assertEquals(
            "https://api.example.com/chat/completions",
            EndpointUrl.resolve("https://api.example.com", false, EndpointUrl.CHAT_COMPLETIONS_PATH).toString(),
        )
        assertEquals(
            "https://api.example.com/models",
            EndpointUrl.resolve("https://api.example.com/", false, EndpointUrl.MODELS_PATH).toString(),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            EndpointUrl.resolve("  https://api.example.com/v1///  ", false, EndpointUrl.CHAT_COMPLETIONS_PATH).toString(),
        )
        assertEquals(
            "https://api.example.com/v1/models",
            EndpointUrl.resolve("https://api.example.com/v1/", false, EndpointUrl.MODELS_PATH).toString(),
        )
    }

    @Test
    fun pastedFullEndpointIsNotDuplicated() {
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            EndpointUrl.resolve("https://api.example.com/v1/chat/completions", false, EndpointUrl.CHAT_COMPLETIONS_PATH).toString(),
        )
        assertEquals(
            "https://api.example.com/v1/models",
            EndpointUrl.resolve("https://api.example.com/v1/chat/completions/", false, EndpointUrl.MODELS_PATH).toString(),
        )
        assertEquals(
            "https://api.example.com/v1/models",
            EndpointUrl.resolve("https://api.example.com/v1/models", false, EndpointUrl.MODELS_PATH).toString(),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            EndpointUrl.resolve("https://api.example.com/v1/models/", false, EndpointUrl.CHAT_COMPLETIONS_PATH).toString(),
        )
    }

    @Test
    fun queryAndFragmentOnBaseAreDropped() {
        val url = EndpointUrl.resolve("https://api.example.com/v1?region=eu#frag", false, EndpointUrl.MODELS_PATH)
        assertEquals("https://api.example.com/v1/models", url.toString())
        assertNull(url.query)
        assertNull(url.fragment)
    }

    @Test
    fun httpIsRejectedUnlessExplicitlyAllowed() {
        val failure = expectInvalid {
            EndpointUrl.resolve("http://localhost:8080/v1", false, EndpointUrl.MODELS_PATH)
        }
        assertTrue(failure.detail.orEmpty().contains("HTTPS"))
        assertEquals(
            "http://localhost:8080/v1/models",
            EndpointUrl.resolve("http://localhost:8080/v1", true, EndpointUrl.MODELS_PATH).toString(),
        )
        assertEquals(
            "http://127.0.0.1:8080/models",
            EndpointUrl.resolve("http://127.0.0.1:8080", true, EndpointUrl.MODELS_PATH).toString(),
        )
    }

    @Test
    fun userInfoIsRejectedEvenWhenInsecureHttpIsAllowed() {
        expectInvalid { EndpointUrl.resolve("https://user:password@api.example.com/v1", false, EndpointUrl.MODELS_PATH) }
        expectInvalid { EndpointUrl.resolve("https://user@api.example.com/v1", false, EndpointUrl.MODELS_PATH) }
        expectInvalid { EndpointUrl.resolve("http://user:password@localhost:8080/v1", true, EndpointUrl.CHAT_COMPLETIONS_PATH) }
    }

    @Test
    fun blankOrMalformedBaseUrlIsRejected() {
        val badUrls = listOf(
            "",
            "   ",
            "not a url",
            "ftp://api.example.com/v1",
            "https://",
            "https://exa mple.com/v1",
            "https://api.example.com/v1\nX-Injected: 1",
        )
        for (bad in badUrls) {
            expectInvalid { EndpointUrl.resolve(bad, true, EndpointUrl.CHAT_COMPLETIONS_PATH) }
        }
    }

    @Test
    fun surroundingWhitespaceIsTrimmed() {
        assertEquals(
            "https://api.example.com/v1/models",
            EndpointUrl.resolve("\thttps://api.example.com/v1\n", false, EndpointUrl.MODELS_PATH).toString(),
        )
    }
}
