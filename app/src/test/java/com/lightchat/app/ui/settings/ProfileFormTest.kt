package com.lightchat.app.ui.settings

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.RemoteModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileFormTest {

    private fun input(
        name: String = "Work",
        baseUrl: String = "https://api.example.com/v1",
        apiKey: String = "",
        clearSavedKey: Boolean = false,
        protocol: ApiProtocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS,
        defaultModelId: String = "",
        allowInsecureHttp: Boolean = false,
    ) = ProfileFormInput(
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        clearSavedKey = clearSavedKey,
        protocol = protocol,
        defaultModelId = defaultModelId,
        allowInsecureHttp = allowInsecureHttp,
    )

    @Test
    fun blankNameIsInvalid() {
        assertFalse(ProfileFormValidator.isNameValid("   "))
        assertFalse(ProfileFormValidator.isNameValid(""))
        assertTrue(ProfileFormValidator.isNameValid("Work"))
    }

    @Test
    fun blankUrlIsReportedAsBlank() {
        assertEquals(UrlError.BLANK, ProfileFormValidator.validateBaseUrl("", false))
        assertEquals(UrlError.BLANK, ProfileFormValidator.validateBaseUrl("   ", true))
    }

    @Test
    fun httpsUrlIsAccepted() {
        assertNull(ProfileFormValidator.validateBaseUrl("https://api.example.com/v1", false))
        assertNull(ProfileFormValidator.validateBaseUrl("  https://api.example.com/v1/  ", false))
        assertNull(ProfileFormValidator.validateBaseUrl("HTTPS://API.EXAMPLE.COM", false))
    }

    @Test
    fun httpUrlRequiresInsecureFlag() {
        assertEquals(
            UrlError.INSECURE_NOT_ALLOWED,
            ProfileFormValidator.validateBaseUrl("http://192.168.1.5:8080/v1", false),
        )
        assertNull(ProfileFormValidator.validateBaseUrl("http://192.168.1.5:8080/v1", true))
    }

    @Test
    fun malformedUrlsAreRejected() {
        assertEquals(UrlError.INVALID, ProfileFormValidator.validateBaseUrl("not a url", true))
        assertEquals(UrlError.INVALID, ProfileFormValidator.validateBaseUrl("ftp://example.com", true))
        assertEquals(
            UrlError.INVALID,
            ProfileFormValidator.validateBaseUrl("https://user:pass@example.com/v1", true),
        )
        assertEquals(UrlError.INVALID, ProfileFormValidator.validateBaseUrl("https://example.com/v1 /x", true))
        assertEquals(UrlError.INVALID, ProfileFormValidator.validateBaseUrl("https://", true))
    }

    @Test
    fun queryStringAndFragmentAreRejectedExplicitly() {
        assertEquals(
            UrlError.QUERY_OR_FRAGMENT,
            ProfileFormValidator.validateBaseUrl("https://api.example.com/v1?api-version=1", false),
        )
        assertEquals(
            UrlError.QUERY_OR_FRAGMENT,
            ProfileFormValidator.validateBaseUrl("https://api.example.com/v1?", false),
        )
        assertEquals(
            UrlError.QUERY_OR_FRAGMENT,
            ProfileFormValidator.validateBaseUrl("https://api.example.com/v1#section", false),
        )
        assertEquals(
            UrlError.QUERY_OR_FRAGMENT,
            ProfileFormValidator.validateBaseUrl("https://api.example.com/v1#", false),
        )
        // Even when HTTP is explicitly allowed, a query/fragment is still not part of the
        // Base URL contract (EndpointUrl would otherwise silently strip it).
        assertEquals(
            UrlError.QUERY_OR_FRAGMENT,
            ProfileFormValidator.validateBaseUrl("http://192.168.1.5:8080/v1?x=1", true),
        )
    }

    @Test
    fun toProfileTrimsValuesAndNeverCarriesPlaintextKey() {
        val profile = ProfileFormMapper.toProfile(
            existing = null,
            input = input(
                name = "  Work  ",
                baseUrl = "  https://api.example.com/v1  ",
                apiKey = "sk-secret",
                defaultModelId = "  gpt-4o-mini  ",
                allowInsecureHttp = true,
            ),
        )
        assertEquals("", profile.id)
        assertEquals("Work", profile.name)
        assertEquals("https://api.example.com/v1", profile.baseUrl)
        assertNull(profile.apiKey)
        assertFalse(profile.hasApiKey)
        assertTrue(profile.allowInsecureHttp)
        assertEquals("gpt-4o-mini", profile.defaultModelId)
        assertEquals(ApiProtocol.OPENAI_CHAT_COMPLETIONS, profile.protocol)
    }

    @Test
    fun blankDefaultModelBecomesNull() {
        val profile = ProfileFormMapper.toProfile(null, input(defaultModelId = "   "))
        assertNull(profile.defaultModelId)
    }

    @Test
    fun editingPreservesIdentityHeadersAndTimeout() {
        val existing = ApiProfile(
            id = "profile-1",
            name = "Old",
            baseUrl = "https://old.example.com/v1",
            hasApiKey = true,
            customHeaders = mapOf("X-Title" to "LightChat"),
            timeoutSeconds = 90,
            createdAt = 111L,
            updatedAt = 222L,
        )
        val profile = ProfileFormMapper.toProfile(
            existing,
            input(name = "New", baseUrl = "https://old.example.com/v2", defaultModelId = "m1"),
        )
        assertEquals("profile-1", profile.id)
        assertEquals("New", profile.name)
        assertEquals("https://old.example.com/v2", profile.baseUrl)
        assertTrue(profile.hasApiKey)
        assertEquals(mapOf("X-Title" to "LightChat"), profile.customHeaders)
        assertEquals(90, profile.timeoutSeconds)
        assertEquals(111L, profile.createdAt)
        assertEquals(222L, profile.updatedAt)
    }

    @Test
    fun newApiKeyIsNullForBlankOrWhitespace() {
        assertNull(ProfileFormMapper.newApiKey(input(apiKey = "")))
        assertNull(ProfileFormMapper.newApiKey(input(apiKey = "   ")))
        assertEquals("sk-abc", ProfileFormMapper.newApiKey(input(apiKey = " sk-abc ")))
    }

    @Test
    fun clearApiKeyOnlyWhenCheckedWithoutTypedKey() {
        assertTrue(ProfileFormMapper.clearApiKey(input(clearSavedKey = true, apiKey = "  ")))
        assertFalse(ProfileFormMapper.clearApiKey(input(clearSavedKey = false)))
        assertFalse(ProfileFormMapper.clearApiKey(input(clearSavedKey = true, apiKey = "sk-new")))
    }

    @Test
    fun overlayKeepsSavedKeyWhenFieldBlank() {
        val saved = ApiProfile(
            id = "p1",
            name = "Saved",
            baseUrl = "https://saved.example.com/v1",
            apiKey = "sk-saved",
            hasApiKey = true,
            timeoutSeconds = 45,
            customHeaders = mapOf("X-A" to "1"),
        )
        val effective = ProfileTestOverlay.overlay(
            saved,
            input(name = "Typed", baseUrl = "https://saved.example.com/v2", defaultModelId = "m2"),
            enteredApiKey = "",
        )
        assertEquals("p1", effective.id)
        assertEquals("Typed", effective.name)
        assertEquals("https://saved.example.com/v2", effective.baseUrl)
        assertEquals("sk-saved", effective.apiKey)
        assertTrue(effective.hasApiKey)
        assertEquals(45, effective.timeoutSeconds)
        assertEquals(mapOf("X-A" to "1"), effective.customHeaders)
        assertEquals("m2", effective.defaultModelId)
    }

    @Test
    fun overlayReplacesKeyWithTypedKey() {
        val saved = ApiProfile(id = "p1", apiKey = "sk-saved", hasApiKey = true)
        val effective = ProfileTestOverlay.overlay(
            saved,
            input(apiKey = " sk-new "),
            enteredApiKey = " sk-new ",
        )
        assertEquals("sk-new", effective.apiKey)
        assertTrue(effective.hasApiKey)
    }

    @Test
    fun overlayClearsKeyWhenClearChecked() {
        val saved = ApiProfile(id = "p1", apiKey = "sk-saved", hasApiKey = true)
        val effective = ProfileTestOverlay.overlay(
            saved,
            input(clearSavedKey = true),
            enteredApiKey = "",
        )
        assertNull(effective.apiKey)
        assertFalse(effective.hasApiKey)
    }

    @Test
    fun overlayCreatesTemporaryProfileWithoutSavedProfile() {
        val effective = ProfileTestOverlay.overlay(
            savedNetworkProfile = null,
            input = input(name = "Temp", baseUrl = "https://temp.example.com/v1", apiKey = "sk-typed"),
            enteredApiKey = "sk-typed",
        )
        assertEquals("", effective.id)
        assertEquals("Temp", effective.name)
        assertEquals("https://temp.example.com/v1", effective.baseUrl)
        assertEquals("sk-typed", effective.apiKey)
        assertTrue(effective.hasApiKey)
    }

    @Test
    fun overlayWithNoKeyLeavesTemporaryProfileKeyless() {
        val effective = ProfileTestOverlay.overlay(null, input(apiKey = ""), enteredApiKey = "")
        assertNull(effective.apiKey)
        assertFalse(effective.hasApiKey)
        assertEquals("", effective.id)
        assertEquals("https://api.example.com/v1", effective.baseUrl)
    }

    @Test
    fun autoDefaultModelPicksFirstModelOnlyWhenDefaultBlank() {
        val fetched = listOf(RemoteModel("model-a"), RemoteModel("model-b"))
        assertEquals("model-a", ProfileTestOverlay.autoDefaultModel(null, fetched))
        assertEquals("model-a", ProfileTestOverlay.autoDefaultModel("  ", fetched))
        assertNull(ProfileTestOverlay.autoDefaultModel("existing", fetched))
        assertNull(ProfileTestOverlay.autoDefaultModel(null, emptyList()))
    }
}
