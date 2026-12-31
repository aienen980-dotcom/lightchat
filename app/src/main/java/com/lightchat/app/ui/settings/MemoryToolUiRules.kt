package com.lightchat.app.ui.settings

import com.lightchat.app.data.MemoryRecipient
import com.lightchat.app.model.capabilities
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.ChatUiState
import com.lightchat.app.ui.chat.OrdinaryRunScreenRules

internal data class MemoryToolSheetScope(val target: ChatTarget?, val draftToken: String)
internal enum class MemoryToolUiStatus {
    READY, UNKNOWN_SUPPORT, READ_DISABLED, MODEL_MISSING,
    MODEL_UNSUPPORTED, RECIPIENT_UNAVAILABLE, WAIT_UNTIL_IDLE, SCOPE_CHANGED,
}
internal data class MemoryToolToggleUi(
    val visible: Boolean, val configured: Boolean, val canEnable: Boolean, val canDisable: Boolean,
    val status: MemoryToolUiStatus,
)
internal data class MemoryToolConsentContext(
    val scope: MemoryToolSheetScope,
    val recipient: MemoryRecipient,
    val toolsAdvertisedSupport: Boolean?,
)

/** A configured local choice is not evidence that any request advertised a tool. */
internal object MemoryToolUiRules {
    fun capture(state: ChatUiState): MemoryToolSheetScope? {
        if (!state.loaded || state.activeTarget is ChatTarget.Temporary) return null
        val token = state.draftToken?.takeIf { it.isNotBlank() } ?: return null
        val target = state.activeTarget
        if (target is ChatTarget.Persisted && state.conversation?.id != target.id) return null
        if (target == null && state.conversation != null) return null
        return MemoryToolSheetScope(target, token)
    }

    fun sameVisibleScope(scope: MemoryToolSheetScope, latest: ChatUiState): Boolean {
        val current = capture(latest) ?: return false
        return current.target == scope.target &&
            (scope.target is ChatTarget.Persisted || current.draftToken == scope.draftToken)
    }

    fun recipient(latest: ChatUiState): MemoryRecipient? {
        val profile = latest.profiles.firstOrNull { it.id == latest.selectedProfileId } ?: return null
        val model = latest.modelsByProfile[profile.id].orEmpty()
            .firstOrNull { it.profileId == profile.id && it.modelId == latest.selectedModelId } ?: return null
        return MemoryRecipient.from(profile, model.modelId)
    }

    private fun selectedModel(latest: ChatUiState) = latest.selectedProfileId?.let { profileId ->
        if (latest.profiles.none { it.id == profileId }) null
        else latest.modelsByProfile[profileId].orEmpty()
            .firstOrNull { it.profileId == profileId && it.modelId == latest.selectedModelId }
    }

    fun present(
        scope: MemoryToolSheetScope, latest: ChatUiState, configured: Boolean,
        globalRead: Boolean, localRead: Boolean, recipientAllowed: Boolean, saving: Boolean = false,
    ): MemoryToolToggleUi {
        if (!sameVisibleScope(scope, latest)) {
            return MemoryToolToggleUi(false, false, false, false, MemoryToolUiStatus.SCOPE_CHANGED)
        }
        val model = selectedModel(latest)
        val support = model?.capabilities()?.tools
        val status = when {
            capture(latest) != scope -> MemoryToolUiStatus.SCOPE_CHANGED
            !globalRead || !localRead -> MemoryToolUiStatus.READ_DISABLED
            model == null -> MemoryToolUiStatus.MODEL_MISSING
            support == false -> MemoryToolUiStatus.MODEL_UNSUPPORTED
            !recipientAllowed || recipient(latest) == null -> MemoryToolUiStatus.RECIPIENT_UNAVAILABLE
            saving || latest.generationSaving || OrdinaryRunScreenRules.present(latest).composerBusy ->
                MemoryToolUiStatus.WAIT_UNTIL_IDLE
            support == null -> MemoryToolUiStatus.UNKNOWN_SUPPORT
            else -> MemoryToolUiStatus.READY
        }
        val canEnable = !configured && !saving &&
            (status == MemoryToolUiStatus.READY || status == MemoryToolUiStatus.UNKNOWN_SUPPORT)
        // An existing setting may be narrowed during a run or when
        // capability, read permission, or that persisted conversation's draft
        // revision changed. An unsaved draft never inherits another token.
        return MemoryToolToggleUi(true, configured, canEnable, configured && !saving, status)
    }

    fun confirmation(
        scope: MemoryToolSheetScope, latest: ChatUiState, configured: Boolean,
        globalRead: Boolean, localRead: Boolean, recipientAllowed: Boolean, saving: Boolean = false,
    ): MemoryToolConsentContext? {
        if (!present(scope, latest, configured, globalRead, localRead, recipientAllowed, saving).canEnable) return null
        val recipient = recipient(latest) ?: return null
        return MemoryToolConsentContext(scope, recipient, selectedModel(latest)?.capabilities()?.tools)
    }
}
