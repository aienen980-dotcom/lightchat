package com.lightchat.app.ui.settings

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.lightchat.app.R
import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.MemoryRecipient
import com.lightchat.app.model.SearchMode
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.ChatUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.lightchat.app.ui.PressAlertDialogBuilder

/** Native privacy controls. Only a visible user confirmation may arm a grant. */
object MemoryPrivacyDialog {
    // Process-only retry reminders, not permission state. The controller is
    // authoritative; this lets a user reopen the dialog after a failed OFF
    // without accidentally treating its runtime denial as a saved setting.
    private val failedOffScopes = LinkedHashSet<String>()
    private fun needsOffRetry(id: String): Boolean = synchronized(failedOffScopes) { id in failedOffScopes }
    private fun recordOffReceipt(id: String, saved: Boolean) {
        synchronized(failedOffScopes) {
            if (saved) {
                failedOffScopes.remove(id)
            } else {
                failedOffScopes.add(id)
                if (failedOffScopes.size > 256) {
                    val oldest = failedOffScopes.iterator()
                    oldest.next()
                    oldest.remove()
                }
            }
            Unit
        }
    }

    private data class ArmContext(
        val target: ChatTarget.Persisted,
        val token: String,
        val recipient: MemoryRecipient,
        val title: String,
        val profileLabel: String,
        val modelLabel: String,
    )

    fun show(
        host: AppCompatActivity,
        initial: ChatUiState,
        latest: () -> ChatUiState,
        privacy: MemoryPrivacyController,
        states: StateFlow<ChatUiState>? = null,
        openProposals: (() -> Unit)? = null,
        onClosed: (() -> Unit)? = null,
    ) {
        if (!initial.loaded || initial.activeTarget is ChatTarget.Temporary) return
        val conversation = initial.activeTarget as? ChatTarget.Persisted
        val toolScope = MemoryToolUiRules.capture(initial)
        val layout = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        val content = ScrollView(host).apply { addView(layout) }
        val explanation = TextView(host).apply {
            text = host.getString(R.string.memory_privacy_explanation)
        }
        val global = CheckBox(host).apply { setText(R.string.memory_privacy_global_read) }
        val local = CheckBox(host).apply { setText(R.string.memory_privacy_conversation_read) }
        val status = TextView(host)
        val allow = Button(host).apply { setText(R.string.memory_privacy_allow_next) }
        val revoke = Button(host).apply { setText(R.string.memory_privacy_revoke) }
        listOf(explanation, global, local, status, allow, revoke).forEach {
            layout.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val toolsPanel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val gap = (12 * resources.displayMetrics.density).toInt()
            setPadding(0, gap, 0, 0)
        }
        toolsPanel.addView(TextView(host).apply {
            setText(R.string.memory_tools_title)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        toolsPanel.addView(TextView(host).apply { setText(R.string.memory_tools_explanation) })
        val tools = CheckBox(host).apply {
            setText(R.string.memory_tools_toggle)
            isSaveEnabled = false
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        val toolStatus = TextView(host)
        val retryDisable = Button(host).apply {
            setText(R.string.memory_tools_retry_disable)
            visibility = View.GONE
        }
        toolsPanel.addView(tools)
        toolsPanel.addView(toolStatus)
        toolsPanel.addView(retryDisable)
        layout.addView(toolsPanel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        var activeDialog: AlertDialog? = null
        var refreshing = false
        var saving = false
        var savingTools = false
        var retryOff = conversation?.id?.let(::needsOffRetry) == true
        var displayAlive = true
        var refreshJob: Job? = null
        val proposals = openProposals?.let { launchReview ->
            Button(host).apply {
                setText(R.string.memory_proposals_title)
                setOnClickListener {
                    val state = latest()
                    if (saving || !isEnabled || !state.loaded || state.activeTarget is ChatTarget.Temporary) return@setOnClickListener
                    activeDialog?.dismiss()
                    launchReview()
                }
                layout.addView(this, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        fun sameVisibleConversation(state: ChatUiState): Boolean =
            conversation != null && state.activeTarget == conversation && state.conversation?.id == conversation.id

        fun armContext(state: ChatUiState): ArmContext? {
            if (!sameVisibleConversation(state) || state.searchMode != SearchMode.OFF ||
                state.streaming || state.activeRunIdentity != null || state.firstDraftAttemptId != null ||
                state.ordinaryRunStates.any { it.identity.target == conversation } ||
                !privacy.globalEnabled() || !privacy.conversationEnabled(requireNotNull(conversation).id)
            ) return null
            val token = state.draftToken ?: return null
            val profile = state.profiles.firstOrNull { it.id == state.selectedProfileId } ?: return null
            val model = state.modelsByProfile[profile.id].orEmpty().firstOrNull {
                it.modelId == state.selectedModelId && it.profileId == profile.id
            } ?: return null
            val recipient = MemoryRecipient.from(profile, model.modelId)?.takeIf { it.sensitiveEligible } ?: return null
            return ArmContext(
                requireNotNull(conversation), token, recipient, state.conversation?.title.orEmpty(),
                profile.name, model.modelId,
            )
        }

        fun toolsConfigured(scope: MemoryToolSheetScope): Boolean = when (val target = scope.target) {
            is ChatTarget.Persisted -> privacy.conversationToolsEnabled(target.id)
            null -> privacy.draftToolsEnabled(scope.draftToken)
            is ChatTarget.Temporary -> false
        }

        fun toolsLocalRead(scope: MemoryToolSheetScope): Boolean =
            (scope.target as? ChatTarget.Persisted)?.let { privacy.conversationEnabled(it.id) } ?: true

        fun toolsProjection(state: ChatUiState): MemoryToolToggleUi? {
            val scope = toolScope ?: return null
            return MemoryToolUiRules.present(
                scope, state, toolsConfigured(scope), privacy.globalEnabled(), toolsLocalRead(scope),
                MemoryToolUiRules.recipient(state) != null, saving,
            )
        }

        fun toolsConfirmation(state: ChatUiState, inProgress: Boolean): MemoryToolConsentContext? {
            val scope = toolScope ?: return null
            return MemoryToolUiRules.confirmation(
                scope, state, toolsConfigured(scope), privacy.globalEnabled(), toolsLocalRead(scope),
                MemoryToolUiRules.recipient(state) != null, inProgress,
            )
        }

        fun refresh() {
            val state = latest()
            val ordinary = state.loaded && state.activeTarget !is ChatTarget.Temporary
            val same = sameVisibleConversation(state)
            val arm = armContext(state)
            refreshing = true
            global.isChecked = privacy.globalEnabled()
            local.isChecked = conversation?.let { privacy.conversationEnabled(it.id) } == true
            global.isEnabled = ordinary && !saving
            local.isEnabled = ordinary && same && !saving
            revoke.isEnabled = ordinary && same && !saving
            allow.isEnabled = ordinary && arm != null && !saving
            status.text = when {
                !ordinary -> host.getString(R.string.memory_privacy_temporary)
                conversation == null -> host.getString(R.string.memory_privacy_saved_required)
                !same -> host.getString(R.string.memory_privacy_scope_changed)
                arm == null -> host.getString(R.string.memory_privacy_grant_unavailable)
                privacy.isArmed(arm.target, arm.token, arm.recipient, SearchMode.OFF) ->
                    host.getString(R.string.memory_privacy_armed)
                else -> host.getString(R.string.memory_privacy_not_armed)
            }
            val toolUi = toolsProjection(state)
            toolsPanel.visibility = if (toolUi?.visible == true) View.VISIBLE else View.GONE
            tools.isChecked = toolUi?.configured == true
            tools.isEnabled = toolUi != null && !retryOff && (toolUi.canEnable || toolUi.canDisable)
            retryDisable.visibility = if (retryOff && toolUi?.visible == true) View.VISIBLE else View.GONE
            retryDisable.isEnabled = !saving
            toolStatus.text = if (toolUi == null || !toolUi.visible) "" else buildString {
                append(host.getString(when {
                    !toolUi.configured -> R.string.memory_tools_configured_off
                    toolScope?.target == null -> R.string.memory_tools_draft_on
                    else -> R.string.memory_tools_configured_on
                }))
                append("\n")
                append(host.getString(when {
                    savingTools -> R.string.memory_tools_saving
                    retryOff -> R.string.memory_tools_disable_failed
                    else -> when (toolUi.status) {
                        MemoryToolUiStatus.READY -> R.string.memory_tools_status_ready
                        MemoryToolUiStatus.UNKNOWN_SUPPORT -> R.string.memory_tools_status_unknown
                        MemoryToolUiStatus.READ_DISABLED -> R.string.memory_tools_status_read_disabled
                        MemoryToolUiStatus.MODEL_MISSING -> R.string.memory_tools_status_model_missing
                        MemoryToolUiStatus.MODEL_UNSUPPORTED -> R.string.memory_tools_status_unsupported
                        MemoryToolUiStatus.RECIPIENT_UNAVAILABLE -> R.string.memory_tools_status_recipient
                        MemoryToolUiStatus.WAIT_UNTIL_IDLE -> R.string.memory_tools_status_busy
                        MemoryToolUiStatus.SCOPE_CHANGED -> R.string.memory_tools_status_stale
                    }
                }))
            }
            proposals?.visibility = if (ordinary) View.VISIBLE else View.GONE
            proposals?.isEnabled = ordinary && !saving
            activeDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !saving
            activeDialog?.setCancelable(!saving)
            activeDialog?.setCanceledOnTouchOutside(!saving)
            refreshing = false
        }

        fun save(action: () -> Boolean) {
            if (saving) return
            saving = true
            refresh()
            host.lifecycleScope.launch {
                val saved = try {
                    withContext(Dispatchers.IO) { action() }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    false
                }
                saving = false
                if (displayAlive && !host.isDestroyed && !host.isFinishing) {
                    if (!saved) Toast.makeText(host, R.string.memory_privacy_save_failed, Toast.LENGTH_LONG).show()
                    refresh()
                }
            }
        }

        fun saveTools(enabled: Boolean, expected: MemoryToolConsentContext? = null) {
            val scope = toolScope ?: return
            val before = latest()
            if (saving || !MemoryToolUiRules.sameVisibleScope(scope, before) ||
                (enabled && (retryOff || expected == null || toolsConfirmation(before, false) != expected))) {
                refresh()
                return
            }
            if (!enabled && !retryOff && !toolsConfigured(scope)) {
                refresh()
                return
            }
            saving = true
            savingTools = true
            refresh()
            host.lifecycleScope.launch {
                // Recheck the exact confirmed ordinary scope/selected recipient
                // before widening. Persisted OFF always targets the displayed
                // conversation, even if its own draft token rotated while busy.
                fun applyChoice(): Boolean? {
                    val current = latest()
                    if (!MemoryToolUiRules.sameVisibleScope(scope, current) ||
                        (enabled && toolsConfirmation(current, false) != expected)) return null
                    return when (val target = scope.target) {
                        is ChatTarget.Persisted -> privacy.setConversationToolsEnabled(
                            target.id, enabled, current.searchMode, expected?.toolsAdvertisedSupport,
                        ).also { result ->
                            // Preserve an actual failed OFF result across dialog
                            // recreation even if the coroutine loses its UI.
                            if (!enabled || result) recordOffReceipt(target.id, result)
                        }
                        null -> privacy.setDraftToolsEnabled(
                            scope.draftToken, enabled, current.searchMode, expected?.toolsAdvertisedSupport,
                        )
                        is ChatTarget.Temporary -> null
                    }
                }
                val saved = try {
                    if (scope.target is ChatTarget.Persisted) withContext(Dispatchers.IO) { applyChoice() }
                    else applyChoice()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    false
                }
                saving = false
                savingTools = false
                if (saved == true) retryOff = false
                if (saved == false && !enabled && scope.target is ChatTarget.Persisted) retryOff = true
                if (!displayAlive || host.isDestroyed || host.isFinishing) return@launch
                if (saved != true) {
                    val message = when {
                        saved == null -> R.string.memory_privacy_scope_changed
                        retryOff -> R.string.memory_tools_disable_failed
                        else -> R.string.memory_tools_save_failed
                    }
                    Toast.makeText(host, message, Toast.LENGTH_LONG).show()
                }
                refresh()
            }
        }

        global.setOnCheckedChangeListener { _, enabled ->
            if (!refreshing && latest().activeTarget !is ChatTarget.Temporary) {
                save { privacy.setGlobalEnabled(enabled) }
            }
        }
        local.setOnCheckedChangeListener { _, enabled ->
            if (!refreshing && sameVisibleConversation(latest()) && conversation != null) {
                save { privacy.setConversationEnabled(conversation.id, enabled) }
            }
        }
        tools.setOnCheckedChangeListener { _, enabled ->
            if (refreshing || saving) return@setOnCheckedChangeListener
            val state = latest()
            val projected = toolsProjection(state)
            if (!enabled) {
                if (projected?.canDisable == true) saveTools(false) else refresh()
                return@setOnCheckedChangeListener
            }
            val expected = toolsConfirmation(state, false)
            // A checked control never represents an unconfirmed choice.
            refresh()
            if (retryOff || expected == null || projected?.canEnable != true) return@setOnCheckedChangeListener
            val profile = state.profiles.firstOrNull { it.id == expected.recipient.profileId }
            val conversationLabel = state.conversation?.title?.takeIf { it.isNotBlank() }
                ?: state.conversation?.id ?: host.getString(R.string.memory_tools_confirm_draft)
            val message = host.getString(
                R.string.memory_tools_confirm_message, conversationLabel,
                profile?.name?.takeIf { it.isNotBlank() } ?: expected.recipient.profileId,
                expected.recipient.modelId, expected.recipient.originLabel(),
            ) + if (expected.toolsAdvertisedSupport == null) {
                "\n\n" + host.getString(R.string.memory_tools_status_unknown)
            } else ""
            PressAlertDialogBuilder(host)
                .setTitle(R.string.memory_tools_confirm_title)
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.memory_tools_enable) { _, _ ->
                    if (!displayAlive) return@setPositiveButton
                    if (toolsConfirmation(latest(), saving) == expected) saveTools(true, expected)
                    else {
                        Toast.makeText(host, R.string.memory_privacy_scope_changed, Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                }
                .show()
        }
        retryDisable.setOnClickListener {
            if (retryOff) saveTools(false)
        }
        allow.setOnClickListener {
            val expected = armContext(latest()) ?: run { refresh(); return@setOnClickListener }
            PressAlertDialogBuilder(host)
                .setTitle(R.string.memory_privacy_confirm_title)
                .setMessage(host.getString(
                    R.string.memory_privacy_confirm_message,
                    expected.title, expected.profileLabel, expected.modelLabel, expected.recipient.originLabel(),
                ))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.memory_privacy_allow_next) { _, _ ->
                    val current = armContext(latest())
                    if (current != null && current == expected && privacy.armSensitive(
                            current.target, current.token, current.recipient, SearchMode.OFF,
                        )
                    ) Toast.makeText(host, R.string.memory_privacy_armed, Toast.LENGTH_SHORT).show()
                    else Toast.makeText(host, R.string.memory_privacy_scope_changed, Toast.LENGTH_SHORT).show()
                    refresh()
                }
                .show()
        }
        revoke.setOnClickListener {
            if (conversation != null && sameVisibleConversation(latest())) {
                privacy.revokeSensitive(conversation.id)
                Toast.makeText(host, R.string.memory_privacy_revoked, Toast.LENGTH_LONG).show()
            }
            refresh()
        }
        val dialog = PressAlertDialogBuilder(host)
            .setTitle(R.string.memory_privacy_title)
            .setView(content)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        activeDialog = dialog
        dialog.setOnDismissListener {
            displayAlive = false
            refreshJob?.cancel()
            onClosed?.invoke()
        }
        refresh()
        dialog.show()
        // Only permission/owner/model/run facts matter. Streaming text and
        // usage ticks must not rebuild/check the dialog repeatedly.
        refreshJob = states?.let { flow ->
            host.lifecycleScope.launch {
                flow.map { state ->
                    val profile = state.profiles.firstOrNull { it.id == state.selectedProfileId }
                    val model = state.modelsByProfile[state.selectedProfileId].orEmpty()
                        .firstOrNull { it.modelId == state.selectedModelId }
                    listOf(state.loaded, state.activeTarget, state.draftToken, state.searchMode,
                        state.streaming, state.activeRunIdentity, state.firstDraftAttemptId,
                        state.firstDraftPhase, state.generationSaving, state.selectedProfileId,
                        state.selectedModelId, profile?.updatedAt, model?.capabilitiesJson,
                        state.ordinaryRunStates)
                }.distinctUntilChanged().collect {
                    if (displayAlive) refresh()
                }
            }
        }
    }
}
