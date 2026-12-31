package com.lightchat.app.ui.settings

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.data.db.ProfileCredentialPolicy
import com.lightchat.app.data.db.ProfileChangedException
import com.lightchat.app.data.security.SecretCipherException

/** Build a draft connection without decrypting an old credential for a changed binding. */
object ProfileNetworkResolver {
    suspend fun resolve(
        expected: ApiProfile?,
        input: ProfileFormInput,
        readMetadata: suspend (String) -> ApiProfile?,
        readNetwork: suspend (String) -> ApiProfile?,
    ): ApiProfile {
        if (expected == null) return ProfileTestOverlay.overlay(null, input, input.apiKey)
        val metadata = readMetadata(expected.id) ?: throw ProfileChangedException()
        if (!ProfileCredentialPolicy.canCommitFetch(expected, metadata)) throw ProfileChangedException()
        val requested = ProfileFormMapper.toProfile(metadata, input)
        val replacement = ProfileFormMapper.newApiKey(input)
        val clear = ProfileFormMapper.clearApiKey(input)
        ProfileCredentialPolicy.requireKeyDecision(metadata, requested, replacement, clear)
        val hasMaskedHeaders = metadata.customHeaders.values.any { it.isEmpty() }
        val saved = if (replacement == null && !clear &&
            (metadata.hasApiKey || (hasMaskedHeaders && ProfileCredentialPolicy.sameBinding(metadata, requested)))) {
            val network = readNetwork(metadata.id) ?: throw ProfileChangedException()
            // A concurrent save between the metadata read and decrypt must not send a
            // different profile's credentials, even when the returned field looks usable.
            val comparable = if (hasMaskedHeaders) com.lightchat.app.data.db.ProfileHeaders.mask(network.customHeaders)
                else network.customHeaders
            if (!ProfileCredentialPolicy.canCommitFetch(metadata, network.copy(apiKey = null, customHeaders = comparable))) {
                throw ProfileChangedException()
            }
            if (metadata.hasApiKey && network.apiKey.isNullOrBlank()) throw SecretCipherException("Stored key is unavailable.")
            network
        } else metadata.copy(customHeaders = metadata.customHeaders.filterValues { it.isNotEmpty() })
        return ProfileTestOverlay.overlay(saved, input, input.apiKey)
    }
}

/** Fetch modifies local models and default selection; unlike Test it needs a committed form. */
object ProfileFetchRules {
    fun requiresSave(saved: ApiProfile?, input: ProfileFormInput): Boolean =
        saved == null || saved.id.isBlank() || ProfileFormMapper.newApiKey(input) != null ||
            input.clearSavedKey || ProfileFormMapper.toProfile(saved, input) != saved
}

/** Only non-secret form fields are serializable. A boolean marks a lost replacement draft. */
object ProfileSavedFormState {
    const val HAS_FORM = "profile_edit.has_form"
    const val NAME = "profile_edit.name"
    const val BASE_URL = "profile_edit.base_url"
    const val DEFAULT_MODEL = "profile_edit.default_model"
    const val ALLOW_HTTP = "profile_edit.allow_http"
    const val CLEAR_KEY = "profile_edit.clear_key"
    const val PROTOCOL = "profile_edit.protocol"
    const val NEEDS_KEY_REENTRY = "profile_edit.needs_key_reentry"

    fun encode(input: ProfileFormInput, needsKeyReentry: Boolean): Map<String, Any> = mapOf(
        HAS_FORM to true,
        NAME to input.name,
        BASE_URL to input.baseUrl,
        DEFAULT_MODEL to input.defaultModelId,
        ALLOW_HTTP to input.allowInsecureHttp,
        CLEAR_KEY to input.clearSavedKey,
        PROTOCOL to input.protocol.name,
        NEEDS_KEY_REENTRY to (needsKeyReentry || input.apiKey.isNotBlank()),
    )
}
