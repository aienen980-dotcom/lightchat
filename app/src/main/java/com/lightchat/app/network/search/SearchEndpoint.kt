package com.lightchat.app.network.search

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Validation and normalization shared by search settings and the search client. */
object SearchEndpoint {
    // SharedPreferences and backups store the endpoint in plain text. OkHttp
    // exposes decoded names so percent-encoding a credential name cannot hide it.
    private fun HttpUrl.containsCredential(): Boolean =
        username.isNotEmpty() || password.isNotEmpty() ||
            queryParameterNames.any(SearchEvidence::hasCredentialParameter)

    internal fun hasCredentials(raw: String): Boolean =
        raw.trim().toHttpUrlOrNull()?.containsCredential() == true

    /**
     * Returns a normalized absolute URL, or throws [IllegalArgumentException]
     * with a user-safe message. Credentials in the URL and fragments are
     * rejected; plain HTTP requires an explicit opt-in.
     */
    fun normalize(raw: String, allowInsecureHttp: Boolean): String {
        val value = raw.trim()
        require(value.isNotEmpty()) { "Search endpoint is required." }
        require(value.length <= 2048) { "Search endpoint is too long." }
        require(!value.any { it.isWhitespace() || it.isISOControl() }) {
            "Search endpoint must not contain spaces or control characters."
        }
        val parsed = value.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Search endpoint must be a valid URL.")
        require(parsed.scheme == "https" || parsed.scheme == "http") {
            "Search endpoint must use HTTPS."
        }
        require(!parsed.containsCredential()) {
            "Search endpoint must not contain embedded credentials."
        }
        require(parsed.fragment == null) { "Search endpoint must not contain a fragment." }
        require(parsed.scheme == "https" || allowInsecureHttp) {
            "Plain HTTP search endpoints require explicit permission."
        }
        return parsed.newBuilder().fragment(null).build().toString()
    }

    // Explicitly supplied public SearXNG host, no query or credentials.
    fun aggregateEndpoint(value: String): String? {
        val url = validOrNull(value, false) ?: return null
        if (url.query != null || url.port != 443 || !SearchFilters.validSite(url.host) ||
            SearchEvidence.publicUrl(value) == null || url.encodedPath != "/search") return null
        return url.toString()
    }

    /** Credential reuse requires the same normalized scheme, host and effective port. */
    fun sameOrigin(
        left: String,
        leftAllowInsecureHttp: Boolean,
        right: String,
        rightAllowInsecureHttp: Boolean,
    ): Boolean {
        val a = validOrNull(left, leftAllowInsecureHttp) ?: return false
        val b = validOrNull(right, rightAllowInsecureHttp) ?: return false
        return a.scheme == b.scheme && a.host == b.host && a.port == b.port
    }

    /** A validated endpoint, or null when a stored value is no longer usable. */
    fun validOrNull(raw: String, allowInsecureHttp: Boolean): HttpUrl? =
        runCatching { normalize(raw, allowInsecureHttp).toHttpUrlOrNull() }.getOrNull()
}
