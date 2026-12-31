package com.lightchat.app.ui.settings

import com.lightchat.app.data.db.ProfileCredentialPolicy
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.RemoteModel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Why a Base URL entered in the profile form cannot be used. */
enum class UrlError {
    BLANK,
    INVALID,
    INSECURE_NOT_ALLOWED,
    QUERY_OR_FRAGMENT,
}

/** Raw values read from the profile form. Kept free of Android types so it is unit-testable. */
data class ProfileFormInput(
    val name: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val clearSavedKey: Boolean = false,
    val protocol: ApiProtocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS,
    val defaultModelId: String = "",
    val allowInsecureHttp: Boolean = false,
)

/**
 * Validation rules for the API profile form. They mirror the network layer's URL policy
 * (`EndpointUrl`) so that a profile the form accepts is not rejected later by the client.
 */
object ProfileFormValidator {

    fun isNameValid(name: String): Boolean = name.isNotBlank()

    /**
     * Returns null when [rawUrl] can be used with [allowInsecureHttp], otherwise the first
     * problem found. Order matters for the UI: an http URL is only flagged as insecure when
     * it is otherwise a valid URL.
     */
    fun validateBaseUrl(rawUrl: String, allowInsecureHttp: Boolean): UrlError? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return UrlError.BLANK
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return UrlError.INVALID
        val url = trimmed.toHttpUrlOrNull() ?: return UrlError.INVALID
        if (url.scheme != "https" && url.scheme != "http") return UrlError.INVALID
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return UrlError.INVALID
        if (url.host.isEmpty()) return UrlError.INVALID
        // EndpointUrl strips any query/fragment before appending /models or
        // /chat/completions. Rejecting them here keeps the form from silently
        // dropping part of what the user typed.
        if (url.query != null || url.fragment != null || trimmed.contains('?') || trimmed.contains('#')) {
            return UrlError.QUERY_OR_FRAGMENT
        }
        if (url.scheme == "http" && !allowInsecureHttp) return UrlError.INSECURE_NOT_ALLOWED
        return null
    }
}

/** Maps form input onto a profile record without ever carrying plaintext keys. */
object ProfileFormMapper {

    fun toProfile(existing: ApiProfile?, input: ProfileFormInput): ApiProfile {
        val base = existing ?: ApiProfile()
        val requested = base.copy(
            name = input.name.trim(),
            protocol = input.protocol,
            baseUrl = input.baseUrl.trim(),
            apiKey = null,
            allowInsecureHttp = input.allowInsecureHttp,
            defaultModelId = input.defaultModelId.trim().ifEmpty { null },
        )
        return requested.copy(customHeaders = ProfileCredentialPolicy.boundHeaders(existing, requested))
    }

    /** New key to encrypt on save, or null when the field is blank (keep/leave unset). */
    fun newApiKey(input: ProfileFormInput): String? = input.apiKey.trim().ifEmpty { null }

    /** Only an explicit "clear" without a typed replacement removes the stored key. */
    fun clearApiKey(input: ProfileFormInput): Boolean =
        input.clearSavedKey && input.apiKey.isBlank()
}

/**
 * Overlays the form's current values onto a saved profile (with its decrypted key) for a
 * connection test or a model fetch. A null [savedNetworkProfile] means the profile is new,
 * has no saved key yet, or the stored key could not be read; the result is then an unsaved
 * temporary profile with a blank id that is only ever used for network calls.
 */
object ProfileTestOverlay {

    fun overlay(
        savedNetworkProfile: ApiProfile?,
        input: ProfileFormInput,
        enteredApiKey: String,
    ): ApiProfile {
        val base = savedNetworkProfile ?: ApiProfile()
        val typedKey = enteredApiKey.trim()
        val requested = base.copy(
            name = input.name.trim(),
            protocol = input.protocol,
            baseUrl = input.baseUrl.trim(),
            allowInsecureHttp = input.allowInsecureHttp,
            defaultModelId = input.defaultModelId.trim().ifEmpty { null },
        )
        ProfileCredentialPolicy.requireKeyDecision(savedNetworkProfile, requested, typedKey, input.clearSavedKey)
        return requested.copy(
            customHeaders = ProfileCredentialPolicy.boundHeaders(savedNetworkProfile, requested),
            apiKey = when {
                typedKey.isNotEmpty() -> typedKey
                input.clearSavedKey -> null
                else -> savedNetworkProfile?.apiKey
            },
            hasApiKey = when {
                typedKey.isNotEmpty() -> true
                input.clearSavedKey -> false
                else -> savedNetworkProfile?.hasApiKey == true
            },
        )
    }

    /**
     * First fetched model id to use as the default, or null when the profile already has a
     * default or nothing usable was fetched.
     */
    fun autoDefaultModel(currentDefaultModelId: String?, fetched: List<RemoteModel>): String? {
        if (!currentDefaultModelId.isNullOrBlank() || fetched.isEmpty()) return null
        return fetched.first().id.trim().ifEmpty { null }
    }
}

