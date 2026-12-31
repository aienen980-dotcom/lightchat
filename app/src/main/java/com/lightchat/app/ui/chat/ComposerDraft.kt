package com.lightchat.app.ui.chat

import java.util.UUID

/** A scope token changes on navigation/committed send; text edits only change its revision. */
data class ComposerDraft(
    val token: String,
    val revision: Long,
    val text: String,
)

/** Main-thread-only draft ownership. The UI and async work never own or consume the draft. */
internal class ComposerDraftSession(initialText: String = "") {
    var current: ComposerDraft = ComposerDraft(newToken(), 0L, initialText)
        private set

    fun isCurrent(token: String): Boolean = current.token == token

    fun updateText(text: String) {
        if (current.text != text) {
            current = current.copy(revision = current.revision + 1, text = text)
        }
    }

    /** Navigation discards pending attachments, but preserves unsent text as before. */
    fun rotateScope() {
        current = ComposerDraft(newToken(), 0L, current.text)
    }

    /** Called only after the user message and all its attachment rows are saved. */
    fun acceptPersisted(attempted: ComposerDraft): Boolean {
        if (!isCurrent(attempted.token)) return false
        val text = if (current.revision == attempted.revision) "" else current.text
        current = ComposerDraft(newToken(), 0L, text)
        return true
    }

    private fun newToken(): String = UUID.randomUUID().toString()
}
