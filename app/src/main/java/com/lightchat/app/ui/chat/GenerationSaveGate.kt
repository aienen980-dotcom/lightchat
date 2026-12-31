package com.lightchat.app.ui.chat

import com.lightchat.app.model.GenerationParams

/** A single process-local save operation, bound to the exact clicked composer and selected model. */
internal class GenerationSaveTicket internal constructor(
    val scope: ChatOptionsScope,
    val model: ChatOptionsModelKey?,
    val params: GenerationParams,
)

/**
 * Main-thread gate. Reserve synchronously before launching the save coroutine,
 * then revalidate the exact ticket and visible scope inside the state mutex.
 * Submission may resume only once that ticket has resolved and been released.
 */
internal class GenerationSaveGate {
    private var active: GenerationSaveTicket? = null
    val pending: Boolean get() = active != null

    fun begin(
        scope: ChatOptionsScope, model: ChatOptionsModelKey?, params: GenerationParams,
        current: ChatUiState,
    ): GenerationSaveTicket? {
        if (active != null || !matches(scope, model, current)) return null
        return GenerationSaveTicket(scope, model, params.copy()).also { active = it }
    }

    fun canCommit(ticket: GenerationSaveTicket, current: ChatUiState): Boolean =
        active === ticket && matches(ticket.scope, ticket.model, current)

    fun finish(ticket: GenerationSaveTicket): Boolean {
        if (active !== ticket) return false
        active = null
        return true
    }

    private fun matches(scope: ChatOptionsScope, model: ChatOptionsModelKey?, current: ChatUiState): Boolean =
        ChatOptionsSheetRules.isCurrent(scope, current) &&
            ChatOptionsSheetRules.selectedModel(current) == model
}
