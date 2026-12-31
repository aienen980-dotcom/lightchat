package com.lightchat.app.domain

import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.capabilities
import com.lightchat.app.network.ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS

internal data class ProviderBudgetLimits(
    val protocol: ApiProtocol,
    val contextWindow: Int?,
    val maxOutputTokens: Int?,
    val inputOnlyLimit: Int? = null,
    val knownTotalLimit: Int? = null,
)

internal sealed interface BudgetPlan {
    data class Ready(
        val inputLimit: Int,
        val wireMaxOutputTokens: Int?,
        val reservedOutputTokens: Int?,
        val automaticOutput: Boolean,
    ) : BudgetPlan
    data class Rejected(val detail: String) : BudgetPlan
}

internal object RequestBudgetPolicy {
    fun limits(protocol: ApiProtocol, model: ModelInfo): ProviderBudgetLimits {
        val meta = model.capabilities()
        return ProviderBudgetLimits(
            protocol = protocol,
            contextWindow = model.contextWindow,
            maxOutputTokens = model.maxOutputTokens,
            inputOnlyLimit = meta.providerInputTokenLimit?.takeIf {
                protocol == ApiProtocol.GEMINI_GENERATE_CONTENT && it > 0
            },
            knownTotalLimit = meta.providerTotalContextTokenLimit?.takeIf {
                protocol == ApiProtocol.GEMINI_GENERATE_CONTENT && it > 0
            },
        )
    }

    fun plan(limits: ProviderBudgetLimits, manualInputCap: Int?, explicitOutputCap: Int?): BudgetPlan {
        val requested = explicitOutputCap?.takeIf { it > 0 }
        val modelOutput = limits.maxOutputTokens?.takeIf { it > 0 }
        val isGemini = limits.protocol == ApiProtocol.GEMINI_GENERATE_CONTENT
        val isAnthropic = limits.protocol == ApiProtocol.ANTHROPIC_MESSAGES
        val inputOnly = limits.inputOnlyLimit?.takeIf { isGemini && it > 0 }
        val total = limits.knownTotalLimit?.takeIf { isGemini && it > 0 }
            ?: limits.contextWindow?.takeIf { inputOnly == null && it > 0 }

        if (total != null && total <= 1) {
            return BudgetPlan.Rejected(
                "The model's context window is too small to fit any input tokens.",
            )
        }

        // Defaults and manual values are upper bounds, never hard requirements:
        // clamp them to the model's declared output limit and keep at least the
        // automatic input reserve inside a known context window.
        val contextOutputCap = total?.let { window ->
            val inputReserve = ContextBudget.automaticOutputReserveTokens(window)
                .coerceIn(1, window - 1)
            window - inputReserve
        }
        val cappedRequested = requested?.let { value ->
            listOfNotNull(value, modelOutput, contextOutputCap).minOrNull()
        }
        val wireOutput = when {
            cappedRequested != null -> cappedRequested
            total != null -> {
                // Reserve what will really be sent, not an estimate of an unknown
                // server choice. Anthropic already has a finite client default.
                val reserve = ContextBudget.automaticOutputReserveTokens(total)
                    .coerceIn(1, total - 1)
                val desired = if (isAnthropic) minOf(reserve, ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS)
                    else reserve
                minOf(desired, modelOutput ?: desired)
            }
            isAnthropic && modelOutput != null && modelOutput < ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS ->
                modelOutput
            // An independent input-only limit does not require us to reserve
            // output inside it. Unknown provider defaults stay unknown.
            else -> null
        }
        val actualReserve = wireOutput ?: ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS.takeIf { isAnthropic }
        val totalInput = total?.let { it - requireNotNull(actualReserve) }
        if (totalInput != null && totalInput <= 0) {
            return BudgetPlan.Rejected("The selected output reserve leaves no input room in the model's context window.")
        }
        val input = listOfNotNull(
            totalInput,
            inputOnly,
            manualInputCap?.takeIf { it > 0 },
        ).minOrNull() ?: ContextBudget.DEFAULT_MAX_INPUT_TOKENS
        return BudgetPlan.Ready(
            inputLimit = input,
            wireMaxOutputTokens = wireOutput,
            reservedOutputTokens = actualReserve,
            automaticOutput = requested == null,
        )
    }
}
