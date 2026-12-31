package com.lightchat.app.ui.chat

internal enum class SaveSheetEffect { WAIT, DISMISS_CONFIRMED, RETAIN_FAILURE, DISMISS_STALE, IGNORE }
internal data class SaveSheetSubmission(val ticket: Long, val effect: SaveSheetEffect)

/** Local acknowledgement lifecycle; actual storage and send admission remain in the ViewModel. */
internal class ChatOptionsSaveInteraction {
    private var sequence = 0L
    private var awaiting: Long? = null
    private var dismissed = false
    val pending: Boolean get() = awaiting != null

    fun begin(): SaveSheetSubmission? {
        if (dismissed || pending) return null
        val ticket = ++sequence
        awaiting = ticket
        return SaveSheetSubmission(ticket, SaveSheetEffect.WAIT)
    }

    fun settle(ticket: Long, success: Boolean, currentScope: Boolean): SaveSheetEffect {
        if (dismissed || awaiting != ticket) return SaveSheetEffect.IGNORE
        awaiting = null
        return when {
            !currentScope -> {
                dismissed = true
                SaveSheetEffect.DISMISS_STALE
            }
            success -> {
                dismissed = true
                SaveSheetEffect.DISMISS_CONFIRMED
            }
            else -> SaveSheetEffect.RETAIN_FAILURE
        }
    }

    fun closed() {
        dismissed = true
        awaiting = null
    }
}
