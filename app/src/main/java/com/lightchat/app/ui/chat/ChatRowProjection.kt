package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageNode

/** One immutable projected adapter row, including all fields that affect actions. */
internal data class ChatRow(
    val target: ChatTarget?,
    val message: MessageNode,
    val branch: BranchInfo?,
    val streaming: Boolean,
    val busy: Boolean,
) {
    val key = MessageHolderKey(target, message.id)
}

internal sealed interface ChatRowChange {
    data class Changed(val start: Int, val count: Int) : ChatRowChange
    data class Inserted(val start: Int, val count: Int) : ChatRowChange
    data object Reset : ChatRowChange
}

internal data class ChatRowUpdate(val rows: List<ChatRow>, val changes: List<ChatRowChange>)

/**
 * Retain unchanged row objects and emit exact changed runs. Verified append
 * inserts the new suffix instead of invalidating historical rows. Deletion,
 * owner/role change and a branch reorder fall back to a safe structural reset.
 */
internal object ChatRowProjection {
    fun update(
        previous: List<ChatRow>,
        target: ChatTarget?,
        messages: List<MessageNode>,
        branchInfo: Map<String, BranchInfo>,
        streamingMessageId: String?,
        busy: Boolean,
    ): ChatRowUpdate {
        fun project(message: MessageNode) =
            ChatRow(target, message, branchInfo[message.id], message.id == streamingMessageId, busy)

        fun rebuild(): ChatRowUpdate = ChatRowUpdate(
            messages.map(::project), listOf(ChatRowChange.Reset),
        )

        if (previous.size > messages.size) return rebuild()
        // Lazily copy row references only once a difference or append is found.
        // No new Row or MessageHolderKey is allocated for unchanged history.
        var projected: ArrayList<ChatRow>? = null
        val changes = ArrayList<ChatRowChange>()
        var firstChanged = -1
        fun destination(prefixCount: Int): ArrayList<ChatRow> =
            projected ?: ArrayList<ChatRow>(messages.size).also {
                it.addAll(previous.subList(0, prefixCount))
                projected = it
            }

        for (index in previous.indices) {
            val old = previous[index]
            val message = messages[index]
            if (old.target != target || old.message.id != message.id || old.message.role != message.role) {
                return rebuild()
            }
            val branch = branchInfo[message.id]
            val streaming = message.id == streamingMessageId
            if (old.message != message || old.branch != branch || old.streaming != streaming || old.busy != busy) {
                destination(index).add(ChatRow(target, message, branch, streaming, busy))
                if (firstChanged < 0) firstChanged = index
            } else {
                projected?.add(old)
                if (firstChanged >= 0) {
                    changes.add(ChatRowChange.Changed(firstChanged, index - firstChanged))
                    firstChanged = -1
                }
            }
        }
        if (firstChanged >= 0) {
            changes.add(ChatRowChange.Changed(firstChanged, previous.size - firstChanged))
        }
        if (messages.size > previous.size) {
            val next = destination(previous.size)
            for (index in previous.size until messages.size) next.add(project(messages[index]))
            changes.add(ChatRowChange.Inserted(previous.size, messages.size - previous.size))
        }
        return ChatRowUpdate(projected ?: previous, changes)
    }
}
