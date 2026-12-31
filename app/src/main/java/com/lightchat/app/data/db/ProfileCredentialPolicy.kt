package com.lightchat.app.data.db

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Safe, credential-free error messages suitable for UI translation. */
class ProfileCredentialBindingException : IllegalStateException("The saved credential cannot be reused for this connection.")
class ProfileChangedException : IllegalStateException("The saved profile changed. Reload it before continuing.")

class ProfileWriteCredentials(val ciphertext: String?, val headers: Map<String, String>)

data class ProfileCredentialBinding(val protocol: ApiProtocol, val scheme: String, val host: String, val port: Int)

/** The protocol and canonical HTTP origin jointly own a profile's stored credentials. */
object ProfileCredentialPolicy {
    private fun parsedOrigin(profile: ApiProfile): HttpUrl? {
        val raw = profile.baseUrl.trim()
        if (raw.isEmpty() || raw.any { it.isWhitespace() || it.isISOControl() }) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null ||
            url.fragment != null || raw.contains('?') || raw.contains('#')) return null
        if (url.scheme == "http" && !profile.allowInsecureHttp) return null
        return url
    }

    fun binding(profile: ApiProfile): ProfileCredentialBinding? {
        val url = parsedOrigin(profile) ?: return null
        return ProfileCredentialBinding(profile.protocol, url.scheme, url.host, url.port)
    }

    fun sameBinding(saved: ApiProfile, requested: ApiProfile): Boolean {
        val previous = binding(saved) ?: return false
        return previous == binding(requested)
    }

    fun shouldInvalidateRemoteModels(saved: ApiProfile?, requested: ApiProfile): Boolean =
        saved != null && !sameBinding(saved, requested)

    /** An inherited remote default does not carry capability authority to a new binding. */
    fun defaultModelAfterRebind(
        saved: ApiProfile?,
        requested: ApiProfile,
        inheritedWasRemote: Boolean,
        explicitlySelected: Boolean,
    ): String? {
        val requestedId = Normalization.modelId(requested.defaultModelId)
        if (shouldInvalidateRemoteModels(saved, requested) && inheritedWasRemote &&
            !explicitlySelected && requestedId == Normalization.modelId(saved?.defaultModelId)) return null
        return requestedId
    }

    fun requireKeyDecision(saved: ApiProfile?, requested: ApiProfile, replacement: String?, clear: Boolean) {
        if (saved != null && (saved.hasApiKey || !saved.apiKey.isNullOrBlank()) &&
            !sameBinding(saved, requested) && replacement.isNullOrBlank() && !clear) {
            throw ProfileCredentialBindingException()
        }
    }

    // Header names are caller-defined; even an unfamiliar header may be an auth secret.
    // This form cannot explicitly authorize new custom headers, so detach all old headers
    // on a changed binding, never only a known-name blacklist.
    fun boundHeaders(saved: ApiProfile?, requested: ApiProfile): Map<String, String> =
        if (saved == null || sameBinding(saved, requested)) requested.customHeaders else emptyMap()

    /** Called with the current database record inside the write transaction, not a UI snapshot. */
    fun resolveWrite(
        existing: ApiProfileRecord?,
        profile: ApiProfile,
        newApiKey: String?,
        clearApiKey: Boolean,
        encrypt: (String) -> String,
    ): ProfileWriteCredentials {
        val saved = existing?.let { RecordMapping.toApiProfile(it) }
        val replacement = newApiKey?.takeIf { it.isNotBlank() }
        requireKeyDecision(saved, profile, replacement, clearApiKey)
        val ciphertext = ApiKeyPolicy.resolveCiphertext(
            existingCiphertext = existing?.apiKeyCiphertext,
            newApiKey = replacement,
            clearApiKey = clearApiKey,
            encrypt = encrypt,
        )
        return ProfileWriteCredentials(ciphertext, boundHeaders(saved, profile))
    }

    /** Only the exact saved metadata revision used by the fetch may receive its response. */
    fun canCommitFetch(expected: ApiProfile, current: ApiProfile?): Boolean =
        expected.id.isNotBlank() && expected.apiKey == null && current != null && expected == current

    /** Wall time may go backwards or repeat. Each committed revision must still advance. */
    fun nextVersion(now: Long, previous: Long?): Long =
        if (previous == null) now else maxOf(now, Math.addExact(previous, 1L))
}
