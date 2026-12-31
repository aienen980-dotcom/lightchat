package com.lightchat.app.ui.chat

/** Identity of the chat that owns an operation, independent of the selection at its completion. */
sealed interface ChatTarget {
    val id: String

    data class Persisted(override val id: String) : ChatTarget
    data class Temporary(override val id: String, val epoch: Long) : ChatTarget
}

data class RunIdentity(val target: ChatTarget, val runId: String)
