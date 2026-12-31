package com.lightchat.app.ui.chat

import android.content.Context
import com.lightchat.app.R

/** Shared native labels for the existing display sanitizer, never a tool invocation. */
internal object ReasoningDisplayLabels {
    fun tool(context: Context, tool: ReasoningSanitizer.Part.Tool, fragment: Boolean): String {
        // A truncated preview or interrupted received marker is not proof that
        // any model/tool is still working. Keep the fragment label neutral.
        if (fragment && tool.pending) return context.getString(R.string.chat_reasoning_tool_fragment)
        val target = tool.target
        return when (tool.kind) {
            ReasoningSanitizer.Kind.SEARCH -> when {
                tool.pending -> context.getString(R.string.chat_reasoning_tool_searching)
                target != null -> context.getString(R.string.chat_reasoning_tool_searched_target, target)
                else -> context.getString(R.string.chat_reasoning_tool_searched)
            }
            ReasoningSanitizer.Kind.FETCH -> when {
                tool.pending -> context.getString(R.string.chat_reasoning_tool_reading)
                target != null -> context.getString(R.string.chat_reasoning_tool_read_target, target)
                else -> context.getString(R.string.chat_reasoning_tool_read)
            }
            ReasoningSanitizer.Kind.OTHER -> if (tool.pending) {
                context.getString(R.string.chat_reasoning_tool_calling)
            } else context.getString(R.string.chat_reasoning_tool_called)
        }
    }
}

