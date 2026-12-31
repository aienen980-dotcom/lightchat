package com.lightchat.app.ui.settings

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.R
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryStatus

internal data class MemoryRow(
    val item: MemoryItem,
    val meta: String,
    val sourcesText: String?,
)

internal enum class MemoryAction { EDIT, PIN, HISTORY, ARCHIVE, DELETE }

/** Recycles cards; action targets are rebound per item rather than captured list positions. */
internal class MemoryAdapter(
    private val onAction: (MemoryAction, MemoryItem) -> Unit,
) : ListAdapter<MemoryRow, MemoryAdapter.Holder>(Diff) {

    init {
        stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_memory, parent, false), onAction)

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    override fun onViewRecycled(holder: Holder) {
        holder.clear()
        super.onViewRecycled(holder)
    }

    internal class Holder(view: View, private val onAction: (MemoryAction, MemoryItem) -> Unit) :
        RecyclerView.ViewHolder(view) {
        private val content = view.findViewById<TextView>(R.id.memoryRowContent)
        private val meta = view.findViewById<TextView>(R.id.memoryRowMeta)
        private val sources = view.findViewById<TextView>(R.id.memoryRowSources)
        private val pin = view.findViewById<TextView>(R.id.memoryRowPin)
        private val archive = view.findViewById<TextView>(R.id.memoryRowArchive)
        private var bound: MemoryItem? = null

        init {
            fun bindAction(id: Int, action: MemoryAction) {
                view.findViewById<View>(id).setOnClickListener {
                    val item = bound ?: return@setOnClickListener
                    if (bindingAdapterPosition == RecyclerView.NO_POSITION) return@setOnClickListener
                    onAction(action, item)
                }
            }
            bindAction(R.id.memoryRowEdit, MemoryAction.EDIT)
            bindAction(R.id.memoryRowPin, MemoryAction.PIN)
            bindAction(R.id.memoryRowHistory, MemoryAction.HISTORY)
            bindAction(R.id.memoryRowArchive, MemoryAction.ARCHIVE)
            bindAction(R.id.memoryRowDelete, MemoryAction.DELETE)
        }

        fun bind(row: MemoryRow) {
            val item = row.item
            bound = item
            content.text = item.content
            meta.text = row.meta
            sources.text = row.sourcesText.orEmpty()
            sources.visibility = if (row.sourcesText.isNullOrEmpty()) View.GONE else View.VISIBLE
            pin.setText(if (item.pinned) R.string.memory_unpin else R.string.memory_pin)
            archive.visibility = if (item.status == MemoryStatus.ACTIVE || item.status == MemoryStatus.ARCHIVED) {
                View.VISIBLE
            } else {
                View.GONE
            }
            archive.setText(if (item.status == MemoryStatus.ACTIVE) R.string.memory_archive else R.string.memory_reactivate)
        }

        fun clear() {
            bound = null
            content.text = ""
            meta.text = ""
            sources.text = ""
            sources.visibility = View.GONE
        }
    }

    private object Diff : DiffUtil.ItemCallback<MemoryRow>() {
        override fun areItemsTheSame(oldItem: MemoryRow, newItem: MemoryRow): Boolean =
            oldItem.item.id == newItem.item.id
        override fun areContentsTheSame(oldItem: MemoryRow, newItem: MemoryRow): Boolean =
            oldItem == newItem
    }
}
