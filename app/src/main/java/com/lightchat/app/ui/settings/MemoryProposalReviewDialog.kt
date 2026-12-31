package com.lightchat.app.ui.settings

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.lightchat.app.R
import com.lightchat.app.data.MemoryProposal
import com.lightchat.app.data.MemoryProposalCursor
import com.lightchat.app.data.MemoryProposalOperation
import com.lightchat.app.data.MemoryProposalPage
import com.lightchat.app.data.MemoryProposalPolicy
import com.lightchat.app.data.MemoryProposalRepository
import com.lightchat.app.data.MemoryProposalReviewResult
import com.lightchat.app.data.MemoryProposalState
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.MemorySensitivity
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.lightchat.app.ui.PressAlertDialogBuilder

/** Real model suggestion queue, deliberately separate from editable MemoryItem rows. */
internal object MemoryProposalReviewDialog {
    fun show(
        host: AppCompatActivity,
        repository: MemoryProposalRepository,
        conversationTitle: (String) -> String? = { null },
        onApplied: () -> Unit = {},
    ) {
        if (host.isFinishing || host.isDestroyed) return
        Screen(host, repository, conversationTitle, onApplied).show()
    }

    private class Screen(
        private val host: AppCompatActivity,
        private val repository: MemoryProposalRepository,
        private val conversationTitle: (String) -> String?,
        private val onApplied: () -> Unit,
    ) {
        private val session = MemoryProposalReviewUiSession()
        private val cursors = mutableListOf<MemoryProposalCursor?>(null)
        private var pageIndex = 0
        private var active = true
        private var loadJob: Job? = null
        private lateinit var dialog: AlertDialog
        private val status = TextView(host).apply { textSize = 13f }
        private val items = ProposalRows(host, conversationTitle)
        private val list = ListView(host).apply {
            adapter = items
            isSaveEnabled = false
        }
        private val previous = Button(host).apply { setText(R.string.memory_previous) }
        private val next = Button(host).apply { setText(R.string.memory_next) }
        private val reload = Button(host).apply { setText(R.string.memory_proposals_retry) }

        fun show() {
            val layout = column(host)
            layout.addView(text(host.getString(R.string.memory_proposals_explanation), secondary = true))
            layout.addView(status)
            val heightDp = (host.resources.configuration.screenHeightDp * 0.42f).toInt().coerceIn(100, 360)
            layout.addView(list, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp),
            ))
            val controls = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            listOf(previous, reload, next).forEach {
                it.minHeight = dp(48)
                controls.addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            layout.addView(controls)
            dialog = PressAlertDialogBuilder(host)
                .setTitle(R.string.memory_proposals_title)
                .setView(layout)
                .setPositiveButton(android.R.string.ok, null)
                .create()
            dialog.setOnDismissListener {
                active = false
                session.closed()
                loadJob?.cancel()
                items.replace(emptyList())
            }
            previous.setOnClickListener { if (pageIndex > 0) load(pageIndex - 1) }
            reload.setOnClickListener { load(pageIndex) }
            next.setOnClickListener {
                val cursor = session.page?.takeUnless { it.busy || it.failed }?.next ?: return@setOnClickListener
                if (session.reviewing) return@setOnClickListener
                val index = pageIndex + 1
                while (cursors.size > index) cursors.removeAt(cursors.lastIndex)
                cursors.add(cursor)
                load(index)
            }
            list.setOnItemClickListener { _, rowView, position, _ ->
                val page = session.page?.takeUnless { it.busy || it.failed } ?: return@setOnItemClickListener
                val bound = items.boundItem(rowView) ?: return@setOnItemClickListener
                if (page.items.getOrNull(position) == bound && !session.reviewing) details(bound)
            }
            dialog.show()
            load(0)
        }

        private fun dp(value:Int): Int = (value * host.resources.displayMetrics.density + 0.5f).toInt()
        private fun text(value: String, secondary: Boolean = false, selectable: Boolean = false): TextView =
            TextView(host).apply {
                text = value
                textSize = if (secondary) 13f else 16f
                setTextColor(ContextCompat.getColor(host, if (secondary) R.color.lc_text_secondary else R.color.lc_text))
                setPadding(0, dp(4), 0, dp(4))
                isSaveEnabled = false
                setTextIsSelectable(selectable)
            }

        private fun column(host: AppCompatActivity): LinearLayout = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            isSaveEnabled = false
        }

        private fun scroll(content: View): ScrollView = ScrollView(host).apply {
            isSaveEnabled = false
            addView(content)
        }

        private fun controlsEnabled(page: MemoryProposalPage?) {
            val shown = page != null && !page.busy && !page.failed && !session.reviewing
            list.isEnabled = shown
            previous.isEnabled = page != null && pageIndex > 0 && !session.reviewing
            next.isEnabled = shown && page?.next != null
            reload.isEnabled = page != null && !session.reviewing
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !session.reviewing
            dialog.setCancelable(!session.reviewing)
            dialog.setCanceledOnTouchOutside(!session.reviewing)
        }

        private fun load(index: Int) {
            if (!active || index !in cursors.indices) return
            val ticket = session.beginLoad() ?: return
            val after = cursors[index]
            loadJob?.cancel()
            pageIndex = index
            items.replace(emptyList())
            status.setText(R.string.memory_proposals_loading)
            controlsEnabled(null)
            loadJob = host.lifecycleScope.launch {
                val page = try {
                    repository.page(after, size = 50)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    MemoryProposalPage(failed = true)
                }
                if (!active || !session.acceptLoad(ticket, page)) return@launch
                items.replace(if (page.busy || page.failed) emptyList() else page.items)
                status.text = when {
                    page.busy -> host.getString(R.string.memory_proposals_busy)
                    page.failed -> host.getString(R.string.memory_proposals_failed)
                    page.items.isEmpty() -> host.getString(R.string.memory_proposals_empty)
                    else -> host.getString(R.string.memory_proposals_page, pageIndex + 1, page.items.size)
                }
                list.setSelection(0)
                controlsEnabled(page)
            }
        }

        private fun scopeLine(item: MemoryProposal): String = host.getString(
            R.string.memory_proposal_scope,
            conversationTitle(item.conversationId)?.takeIf { it.isNotBlank() } ?: item.conversationId,
            item.conversationId,
        )

        private fun time(value: Long): String = DateFormat.getDateTimeInstance(
            DateFormat.MEDIUM, DateFormat.SHORT, host.resources.configuration.locales[0],
        ).format(Date(value))

        private fun details(item: MemoryProposal) {
            if (!active) return
            val page = session.page?.takeUnless { it.busy || it.failed } ?: return
            if (session.reviewing || page.items.none { it == item }) return
            val now = System.currentTimeMillis()
            if (item.state == MemoryProposalState.PENDING_REVIEW &&
                !MemoryProposalPolicy.activeAt(item.createdAt, item.expiresAt, now)) {
                // Reload the real row rather than displaying an expired cached body.
                load(pageIndex)
                return
            }
            val actions = MemoryProposalReviewRules.actions(item, now)
            val form = column(host)
            form.addView(text(host.getString(stateLabel(item.state))))
            form.addView(text(scopeLine(item), secondary = true, selectable = true))
            form.addView(text(host.getString(R.string.memory_proposal_receipt, item.receipt), secondary = true, selectable = true))
            form.addView(text(host.getString(R.string.memory_proposal_source, item.sourceMessageId), secondary = true, selectable = true))
            if (!item.sourceProfileId.isNullOrBlank() && !item.sourceModelId.isNullOrBlank()) {
                form.addView(text(host.getString(
                    R.string.memory_proposal_source_model, item.sourceProfileId, item.sourceModelId,
                ), secondary = true))
            }
            form.addView(text(host.getString(
                R.string.memory_proposal_category,
                MemoryPolicy.categoryLabel(item.category, host.resources.configuration.locales[0].language == "zh"),
            ), secondary = true))
            form.addView(text(host.getString(R.string.memory_proposal_created, time(item.createdAt)), secondary = true))
            form.addView(text(host.getString(R.string.memory_proposal_expires, time(item.expiresAt)), secondary = true))
            item.reviewedAt?.let {
                form.addView(text(host.getString(R.string.memory_proposal_reviewed, time(it)), secondary = true))
            }

            if (item.state == MemoryProposalState.PENDING_REVIEW) {
                form.addView(text(host.getString(R.string.memory_proposal_body), secondary = true))
                form.addView(text(item.content, selectable = true))
                form.addView(text(host.getString(R.string.memory_proposal_quote), secondary = true))
                form.addView(text(item.sourceQuote, selectable = true))
            } else {
                // Never present terminal duplicate raw proposals, even if a
                // legacy row has unexpected nonempty content.
                form.addView(text(host.getString(R.string.memory_proposal_terminal_body), secondary = true))
            }
            if (item.operation == MemoryProposalOperation.UPDATE) {
                val id = item.targetMemoryId
                val version = item.targetVersion
                if (id != null && version != null) {
                    form.addView(text(host.getString(R.string.memory_proposal_target, id, version),
                        secondary = true, selectable = true))
                }
                if (item.state == MemoryProposalState.PENDING_REVIEW) {
                    val old = item.targetContent
                    if (!old.isNullOrBlank() && !id.isNullOrBlank() && (version ?: 0) > 0) {
                        form.addView(text(host.getString(R.string.memory_proposal_target_body), secondary = true))
                        form.addView(text(old, selectable = true))
                    } else form.addView(text(host.getString(R.string.memory_proposal_target_unavailable), secondary = true))
                }
            }
            val builder = PressAlertDialogBuilder(host)
                .setTitle(operationLabel(item.operation))
                .setView(scroll(form))
                .setNegativeButton(android.R.string.cancel, null)
            if (actions.approve) builder.setPositiveButton(R.string.memory_proposal_approve) { _, _ ->
                confirmApprove(item)
            }
            if (actions.reject) builder.setNeutralButton(R.string.memory_proposal_reject) { _, _ ->
                PressAlertDialogBuilder(host)
                    .setTitle(R.string.memory_proposal_confirm_reject)
                    .setMessage(R.string.memory_proposal_confirm_reject_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.memory_proposal_reject) { _, _ ->
                        review(item, ProposalReviewAction.REJECT, null)
                    }
                    .show()
            }
            builder.show()
        }

        private fun confirmApprove(item: MemoryProposal) {
            val actions = MemoryProposalReviewRules.actions(item, System.currentTimeMillis())
            if (!actions.approve || actions.defaultSensitivity == null) {
                changed()
                return
            }
            val form = column(host)
            form.addView(text(scopeLine(item), secondary = true))
            form.addView(text(item.content, selectable = true))
            form.addView(text(host.getString(R.string.memory_proposal_sensitivity), secondary = true))
            form.addView(text(host.getString(R.string.memory_proposal_sensitivity_explanation), secondary = true))
            val group = RadioGroup(host).apply { orientation = LinearLayout.VERTICAL }
            val choices = linkedMapOf<Int, MemorySensitivity>()
            for (sensitivity in actions.sensitivityChoices) {
                val id = View.generateViewId()
                choices[id] = sensitivity
                group.addView(RadioButton(host).apply {
                    this.id = id
                    setText(sensitivityLabel(sensitivity))
                    minHeight = dp(48)
                })
                if (sensitivity == actions.defaultSensitivity) group.check(id)
            }
            form.addView(group)
            PressAlertDialogBuilder(host)
                .setTitle(R.string.memory_proposal_confirm_approve)
                .setView(scroll(form))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.memory_proposal_approve) { _, _ ->
                    val sensitivity = choices[group.checkedRadioButtonId] ?: return@setPositiveButton
                    review(item, ProposalReviewAction.APPROVE, sensitivity)
                }
                .show()
        }

        private fun changed() {
            if (!active) return
            Toast.makeText(host, R.string.memory_proposal_result_changed, Toast.LENGTH_LONG).show()
            load(pageIndex)
        }

        private fun review(item: MemoryProposal, action: ProposalReviewAction, sensitivity: MemorySensitivity?) {
            if (!active) return
            val ticket = session.beginReview(item, action, sensitivity, System.currentTimeMillis()) ?: run {
                if (!session.reviewing) changed()
                return
            }
            status.setText(R.string.memory_proposal_review_in_progress)
            controlsEnabled(session.page)
            host.lifecycleScope.launch {
                val result = try {
                    when (ticket.action) {
                        ProposalReviewAction.APPROVE -> repository.approve(ticket.id, requireNotNull(ticket.sensitivity))
                        ProposalReviewAction.REJECT -> repository.reject(ticket.id)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    MemoryProposalReviewResult.FAILED
                }
                val settled = session.completeReview(ticket, result) ?: return@launch
                if (!active || host.isDestroyed || host.isFinishing) return@launch
                // Only APPLIED from the actual transaction refreshes ACTIVE memories.
                if (settled == MemoryProposalReviewResult.APPLIED) onApplied()
                Toast.makeText(host, resultLabel(settled), Toast.LENGTH_LONG).show()
                load(pageIndex)
            }
        }
    }

    /** Native ListView recycling. Model text is plain, separate from trusted status. */
    private class ProposalRows(
        private val host: AppCompatActivity,
        private val conversationTitle: (String) -> String?,
    ) : BaseAdapter() {
        private var rows: List<MemoryProposal> = emptyList()
        private data class Holder(
            val root: LinearLayout, val title: TextView, val meta: TextView, val preview: TextView,
            var bound: MemoryProposal? = null,
        )

        fun replace(value: List<MemoryProposal>) {
            rows = value
            notifyDataSetChanged()
        }

        fun boundItem(view: View): MemoryProposal? = (view.tag as? Holder)?.bound

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): MemoryProposal = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = convertView?.tag as? Holder ?: run {
                fun dp(value:Int):Int = (value * host.resources.displayMetrics.density + 0.5f).toInt()
                val root = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    minimumHeight = dp(48)
                    isSaveEnabled = false
                }
                val title = TextView(host).apply {
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(host,R.color.lc_text))
                }
                val meta = TextView(host).apply {
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(host,R.color.lc_text_secondary))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val preview = TextView(host).apply {
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(host,R.color.lc_text))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    isSaveEnabled = false
                }
                root.addView(title)
                root.addView(meta)
                root.addView(preview)
                Holder(root,title,meta,preview).also { root.tag = it }
            }
            val item = getItem(position)
            holder.bound = item
            holder.title.text = host.getString(operationLabel(item.operation)) + " · " + host.getString(stateLabel(item.state))
            holder.meta.text = (conversationTitle(item.conversationId)?.takeIf { it.isNotBlank() } ?: item.conversationId) +
                " · " + item.receipt
            val preview = item.content.takeIf { item.state == MemoryProposalState.PENDING_REVIEW &&
                MemoryProposalPolicy.activeAt(item.createdAt,item.expiresAt,System.currentTimeMillis()) }.orEmpty()
            holder.preview.text = preview.replace('\n',' ').replace('\r',' ').take(120)
            holder.preview.visibility = if (preview.isEmpty()) View.GONE else View.VISIBLE
            return holder.root
        }
    }

    private fun operationLabel(operation: MemoryProposalOperation): Int = when (operation) {
        MemoryProposalOperation.CREATE -> R.string.memory_proposal_create
        MemoryProposalOperation.UPDATE -> R.string.memory_proposal_update
    }

    private fun stateLabel(state: MemoryProposalState): Int = when (state) {
        MemoryProposalState.PENDING_REVIEW -> R.string.memory_proposal_pending
        MemoryProposalState.APPROVED -> R.string.memory_proposal_approved
        MemoryProposalState.REJECTED -> R.string.memory_proposal_rejected
        MemoryProposalState.STALE -> R.string.memory_proposal_stale
    }

    private fun sensitivityLabel(sensitivity: MemorySensitivity): Int = when (sensitivity) {
        MemorySensitivity.NORMAL -> R.string.memory_sensitivity_normal
        MemorySensitivity.PERSONAL -> R.string.memory_sensitivity_personal
        MemorySensitivity.SENSITIVE -> R.string.memory_sensitivity_sensitive
    }

    private fun resultLabel(result: MemoryProposalReviewResult): Int = when (result) {
        MemoryProposalReviewResult.APPLIED -> R.string.memory_proposal_result_applied
        MemoryProposalReviewResult.REJECTED -> R.string.memory_proposal_result_rejected
        MemoryProposalReviewResult.STALE -> R.string.memory_proposal_result_stale
        MemoryProposalReviewResult.ALREADY_REVIEWED -> R.string.memory_proposal_result_already
        MemoryProposalReviewResult.NOT_FOUND -> R.string.memory_proposal_result_missing
        MemoryProposalReviewResult.BUSY -> R.string.memory_proposal_result_busy
        MemoryProposalReviewResult.FAILED -> R.string.memory_proposal_result_failed
        MemoryProposalReviewResult.DENIED -> R.string.memory_proposal_result_denied
    }
}
