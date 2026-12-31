package com.lightchat.app.ui.chat

import com.lightchat.app.domain.BudgetPlan
import com.lightchat.app.domain.RequestBudgetPolicy
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.ModelInfo

/** The exact local effective input limit, separate from a model declaration and previous usage. */
internal data class ContextBudgetPresentation(
    val limitTokens: Int,
    val defaultLimit: Boolean,
    val requestedInputLimit: Int? = null,
    val providerTotalLimit: Int? = null,
    val providerInputLimit: Int? = null,
    val reservedOutputTokens: Int? = null,
    val budgetProblem: String? = null,
)

internal object ContextBudgetPresentationPolicy {
    fun plan(protocol: ApiProtocol?, model: ModelInfo?, params: GenerationParams): ContextBudgetPresentation {
        val requested = params.contextLimit?.takeIf { it > 0 }
        if (protocol == null || model == null) return ContextBudgetPresentation(
            limitTokens = 0, defaultLimit = false, requestedInputLimit = requested,
            budgetProblem = "",
        )
        val limits = RequestBudgetPolicy.limits(protocol, model)
        val inputOnly = limits.inputOnlyLimit?.takeIf { it > 0 }
        val total = limits.knownTotalLimit?.takeIf { it > 0 }
            ?: limits.contextWindow?.takeIf { inputOnly == null && it > 0 }
        return when (val plan = RequestBudgetPolicy.plan(limits, params.contextLimit, params.maxOutputTokens)) {
            is BudgetPlan.Ready -> ContextBudgetPresentation(
                limitTokens = plan.inputLimit,
                defaultLimit = requested == null && total == null && inputOnly == null,
                requestedInputLimit = requested, providerTotalLimit = total, providerInputLimit = inputOnly,
                reservedOutputTokens = plan.reservedOutputTokens,
            )
            is BudgetPlan.Rejected -> ContextBudgetPresentation(
                limitTokens = 0, defaultLimit = false, requestedInputLimit = requested,
                providerTotalLimit = total, providerInputLimit = inputOnly, budgetProblem = plan.detail,
            )
        }
    }
}
