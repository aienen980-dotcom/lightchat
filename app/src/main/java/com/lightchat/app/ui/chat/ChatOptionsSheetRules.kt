package com.lightchat.app.ui.chat

/** Scope of one real options sheet; a new unsaved draft is not the same null target. */
internal data class ChatOptionsScope(val target: ChatTarget?, val draftToken: String?)
internal data class ChatOptionsModelKey(val profileId: String, val modelId: String)

internal object ChatOptionsSheetRules {
    fun capture(state: ChatUiState): ChatOptionsScope? =
        if (!state.loaded || state.draftToken.isNullOrBlank() || OrdinaryRunScreenRules.present(state).composerBusy) null
        else ChatOptionsScope(state.activeTarget, state.draftToken)

    fun isCurrent(scope: ChatOptionsScope, latest: ChatUiState): Boolean =
        latest.loaded && !scope.draftToken.isNullOrBlank() &&
            latest.draftToken == scope.draftToken && latest.activeTarget == scope.target &&
            !OrdinaryRunScreenRules.present(latest).composerBusy

    fun selectedModel(state: ChatUiState): ChatOptionsModelKey? {
        val profile = state.selectedProfileId ?: return null
        val model = state.selectedModelId ?: return null
        return if (state.modelsByProfile[profile].orEmpty().any { it.modelId == model }) ChatOptionsModelKey(profile, model) else null
    }

    /** Never apply the checkbox to another model if selecting the intended one has not succeeded. */
    fun canApplyVision(scope: ChatOptionsScope, requested: ChatOptionsModelKey?, latest: ChatUiState): Boolean =
        isCurrent(scope, latest) && scope.target !is ChatTarget.Temporary &&
            requested != null && selectedModel(latest) == requested

    fun sheetWidthPx(availableWidthPx: Int, maximumWidthPx: Int): Int =
        minOf(availableWidthPx.coerceAtLeast(1), maximumWidthPx.coerceAtLeast(1))
}
