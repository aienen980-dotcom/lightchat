package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import okhttp3.HttpUrl
import okhttp3.Request
import java.util.UUID

/**
 * OpenCode Go rejects chat requests that do not carry a stable per-conversation
 * `x-opencode-session` header (HTTP 400 MissingSessionID). OpenCode's own clients
 * send it to improve routing and prompt caching.
 *
 * The header is attached only to OpenCode gateways, or to proxy paths that preserve
 * the `/inference/go` or `/zen/go` gateway suffix. A nonblank user-supplied header
 * always wins so custom gateways remain configurable. The value is a conversation
 * UUID, never an API key or user content.
 *
 * Every chat request also carries the universal `x-session-id` header with the same
 * conversation UUID when the conversation id is nonblank. Model-list requests do not
 * pass through [apply], so they never receive session headers.
 */
internal object OpenCodeSession {
    const val HEADER = "x-opencode-session"
    const val SESSION_HEADER = "x-session-id"

    fun needsSession(url: HttpUrl): Boolean {
        val host = url.host.lowercase()
        if (host == "opencode.ai" || host.endsWith(".opencode.ai")) return true
        val path = url.encodedPath.lowercase()
        return path.contains("/inference/go") || path.contains("/zen/go")
    }

    fun apply(
        builder: Request.Builder,
        url: HttpUrl,
        profile: ApiProfile,
        conversationId: String?,
    ): Request.Builder {
        val conversation = conversationId?.trim()?.takeIf { it.isNotEmpty() }
        val customSession = customHeaderValue(profile, HEADER)
        val customUniversal = customHeaderValue(profile, SESSION_HEADER)
        if (!needsSession(url)) {
            if (customUniversal != null) {
                builder.header(SESSION_HEADER, customUniversal)
            } else if (conversation != null) {
                builder.header(SESSION_HEADER, conversation)
            }
            return builder
        }
        val session = conversation
            ?: UUID.randomUUID().toString()
        if (customSession != null) {
            builder.header(HEADER, customSession)
        } else {
            builder.header(HEADER, session)
        }
        if (customUniversal != null) {
            builder.header(SESSION_HEADER, customUniversal)
        } else if (conversation != null) {
            builder.header(SESSION_HEADER, conversation)
        }
        return builder
    }

    private fun customHeaderValue(profile: ApiProfile, name: String): String? =
        profile.customHeaders.entries
            .firstOrNull { it.key.trim().equals(name, ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
}
