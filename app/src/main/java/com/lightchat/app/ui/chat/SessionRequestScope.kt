package com.lightchat.app.ui.chat

import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.OpenCodeSession

/**
 * A temporary provider request must not reuse an ordinary fixed session
 * override. Remove only the two known routing headers from a transient copy
 * of the profile, and let the actual provider client apply this temporary UUID.
 * The original profile (including all authentication and other custom headers)
 * stays untouched. A missing temporary run token is an admission error.
 */
internal fun scopedChatRequest(
    request: ChatRequest,
    target: ChatTarget,
    permit: DispatchPermit?,
): ChatRequest = when (target) {
    is ChatTarget.Persisted -> request.copy(conversationId = target.id, dispatchPermit = null)
    is ChatTarget.Temporary -> {
        val isolated = request.profile.customHeaders.filterKeys { key ->
            val name = key.trim()
            !name.equals(OpenCodeSession.SESSION_HEADER, ignoreCase = true) &&
                !name.equals(OpenCodeSession.HEADER, ignoreCase = true)
        }
        request.copy(
            profile = request.profile.copy(customHeaders = isolated),
            conversationId = target.id,
            dispatchPermit = requireNotNull(permit) { "Temporary request requires an active run permit." },
        )
    }
}
