package com.lightchat.app.ui.chat

import com.lightchat.app.markdown.MarkdownOwnerToken

internal data class MessageHolderKey(val target: ChatTarget?, val messageId: String)

internal class MessageHolderBinding {
    class Ticket internal constructor(val key: MessageHolderKey) {
        val markdownOwner = MarkdownOwnerToken()
    }

    data class Bound(val ticket: Ticket, val resetFields: Boolean)

    private var current: Ticket? = null

    fun bind(key: MessageHolderKey): Bound {
        val previous = current
        if (previous != null && previous.key == key) return Bound(previous, false)
        val ticket = Ticket(key)
        current = ticket
        return Bound(ticket, resetFields = previous != null)
    }

    fun isCurrent(ticket: Ticket): Boolean = current === ticket

    fun recycle(): Boolean {
        val wasBound = current != null
        current = null
        return wasBound
    }
}
