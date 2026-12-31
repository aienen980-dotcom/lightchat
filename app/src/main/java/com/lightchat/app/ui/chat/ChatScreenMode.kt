package com.lightchat.app.ui.chat

/** Pure projection of typed chat ownership, no session/storage engine. */
internal data class ChatScreenMode(
    val temporary: Boolean,
    val showTemporaryEntry: Boolean,
    val enableTemporaryEntry: Boolean,
    val showAttachments: Boolean,
    val allowHistoryManagement: Boolean,
    val otherChatGenerating: Boolean,
)

internal data class StopScope(val target: ChatTarget?, val run: RunIdentity?, val firstDraftAttemptId: String? = null)

internal object ChatScreenRules {
    fun present(
        loaded: Boolean,
        streaming: Boolean,
        target: ChatTarget?,
        run: RunIdentity?,
        canImportAttachments: Boolean,
    ): ChatScreenMode {
        val temporary = target is ChatTarget.Temporary
        val entry = loaded && !temporary
        val runningTarget = run?.target
        return ChatScreenMode(
            temporary = temporary,
            showTemporaryEntry = entry,
            enableTemporaryEntry = entry && !streaming,
            showAttachments = canImportAttachments,
            allowHistoryManagement = !temporary,
            otherChatGenerating = streaming &&
                runningTarget is ChatTarget.Persisted && runningTarget != target,
        )
    }

    // Conservatively suppress saving during both directions of a UI transition.
    fun canSaveActivity(rendered: ChatTarget?, latest: ChatTarget?): Boolean =
        rendered !is ChatTarget.Temporary && latest !is ChatTarget.Temporary

    fun resetPrivateAdapter(previous: ChatTarget?, next: ChatTarget?): Boolean =
        previous != next && (previous is ChatTarget.Temporary || next is ChatTarget.Temporary)

    fun confirmedExit(expected: ChatTarget.Temporary, actual: ChatTarget?): Boolean = expected == actual

    // Preparation has no run id yet; a later registered run or changed target is
    // a different displayed action. Ordinary single-global-run semantics remain.
    fun stopScope(
        renderedTarget: ChatTarget?,
        renderedRun: RunIdentity?,
        renderedBusy: Boolean,
        latestTarget: ChatTarget?,
        latestRun: RunIdentity?,
        latestBusy: Boolean,
    ): StopScope? {
        if (!renderedBusy || !latestBusy || renderedTarget != latestTarget || renderedRun != latestRun) {
            return null
        }
        return StopScope(renderedTarget, renderedRun)
    }

    fun acceptsComposerToken(rendered: String?, latest: String): Boolean =
        rendered != null && rendered == latest
}
