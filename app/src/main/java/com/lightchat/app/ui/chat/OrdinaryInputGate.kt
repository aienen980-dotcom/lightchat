package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ChatContext

/**
 * Validate the new USER's materialized wire payload, not just eligibility
 * estimates. Historical attachment degradation remains the context builder's
 * responsibility; this gate does not validate image format or download data.
 */
internal object OrdinaryInputGate {
    fun hasActualNewestUser(context: ChatContext, userId: String): Boolean {
        if (userId.isBlank() || context.keptMessageIds.size != context.messages.size ||
            context.keptMessageIds.lastOrNull() != userId
        ) return false
        val newest = context.messages.lastOrNull() ?: return false
        return newest.role == "user" && (newest.content.isNotBlank() ||
            newest.images.any { it.mimeType.isNotBlank() && it.dataBase64.isNotBlank() })
    }
}
