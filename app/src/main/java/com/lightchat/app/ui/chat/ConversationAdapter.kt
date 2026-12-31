package com.lightchat.app.ui.chat

import android.content.Context
import android.graphics.Color
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.R
import com.lightchat.app.model.Conversation
import java.util.Locale
import java.util.TimeZone

/** RUNNING includes actual admitted/preparation work; not a promise of HTTP collection. */
internal fun ordinaryRunLabel(context: Context, state: ConversationRunState): String =
    when (state.phase) {
        ConversationRunPhase.RUNNING -> context.getString(R.string.chat_run_phase_running)
        ConversationRunPhase.CANCELLING -> context.getString(R.string.chat_run_phase_cancelling)
        ConversationRunPhase.QUEUED -> state.queuePosition?.takeIf { it > 0 }?.let {
            context.getString(R.string.chat_run_phase_queued_position, it)
        } ?: context.getString(R.string.chat_run_phase_queued)
    }

/**
 * Conversation list for the history drawer. The list is already ordered by the
 * repository (most recently updated first); rows only render and forward clicks.
 */
internal class ConversationAdapter(
    private val callbacks: Callbacks,
) : RecyclerView.Adapter<ConversationAdapter.Holder>() {

    interface Callbacks {
        fun onConversationClicked(conversation: Conversation)
        fun onConversationLongClicked(conversation: Conversation)
    }

    private var items: List<Conversation> = emptyList()
    private var activeId: String? = null
    private var allowManagement = true
    private var runStates: Map<String, ConversationRunState> = emptyMap()

    init {
        setHasStableIds(true)
    }

    fun submit(
        conversations: List<Conversation>,
        activeConversationId: String?,
        allowHistoryManagement: Boolean,
        ordinaryRuns: Map<String, ConversationRunState>,
    ) {
        if (items == conversations && activeId == activeConversationId &&
            allowManagement == allowHistoryManagement && runStates == ordinaryRuns
        ) return
        items = conversations
        activeId = activeConversationId
        allowManagement = allowHistoryManagement
        runStates = ordinaryRuns
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = stableRowId(items[position].id)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_conversation, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val conversation = items[position]
        val context = holder.itemView.context

        holder.title.text = conversation.title.ifBlank { context.getString(R.string.chat_new_chat) }
        holder.time.text = ChatTimeFormatting.format(
            timestampMillis = conversation.updatedAt,
            nowMillis = System.currentTimeMillis(),
            locale = Locale.getDefault(),
            timeZone = TimeZone.getDefault(),
            todayLabel = context.getString(R.string.common_today),
        )
        val run = runStates[conversation.id]
        holder.runState.text = run?.let { ordinaryRunLabel(context, it) }.orEmpty()
        holder.runState.visibility = if (run != null) View.VISIBLE else View.GONE
        holder.itemView.setBackgroundColor(
            if (conversation.id == activeId) {
                ContextCompat.getColor(context, R.color.lc_selected)
            } else {
                Color.TRANSPARENT
            },
        )
        holder.itemView.setOnClickListener { callbacks.onConversationClicked(conversation) }
        if (allowManagement) {
            holder.itemView.setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onConversationLongClicked(conversation)
                true
            }
        } else {
            holder.itemView.setOnLongClickListener(null)
        }
        holder.itemView.isLongClickable = allowManagement
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.chat_conversation_title)
        val time: TextView = view.findViewById(R.id.chat_conversation_time)
        val runState: TextView = view.findViewById(R.id.chat_conversation_run_state)
    }
}
