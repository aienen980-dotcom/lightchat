package com.lightchat.app.ui.chat

import android.content.Context
import com.lightchat.app.R
import com.lightchat.app.model.TokenUsage
import java.util.Locale

/**
 * Android string-resource formatting for the pure numbers in [ChatUsage.kt].
 * Every label lives in strings_chat.xml and values-zh-rCN/strings_chat.xml.
 */
internal object ChatUsageFormatting {

    fun localeOf(context: Context): Locale =
        context.resources.configuration.locales[0] ?: Locale.getDefault()

    /** Exactly the same eligibility as the formatter, without building detail strings. */
    fun hasMessageUsage(usage: TokenUsage?): Boolean {
        if (usage == null) return false
        if (ChatUsageMath.normalize(usage) != null) return true
        if (usage.latency?.valid() == true) return true
        if (usage.dnsMs != null || usage.connectMs != null || usage.tlsMs != null ||
            usage.requestBodyMs != null || usage.responseHeadersMs != null || usage.firstSseMs != null ||
            usage.firstTokenMs != null || usage.renderLatencyMs != null) return true
        return usage.memoryLookups != null || usage.memoryProposals != null || usage.toolsEnabled != null || usage.searchAttempted != null || usage.hasImages != null ||
            usage.protocol != null || usage.channel != null || usage.sessionFingerprint != null ||
            usage.upstreamMs != null || usage.responseIdPrefix != null ||
            ChatUsageMath.cacheHitPercent(usage) != null || ChatUsageMath.promptDeltaPercent(usage) != null
    }

    /**
     * Formats one message's usage, preserving which fields the provider
     * actually reported. Returns null when there is nothing usable to show.
     */
    fun formatMessageUsage(context: Context, usage: TokenUsage?): String? {
        val parts = ArrayList<String>(2)
        ChatUsageMath.normalize(usage)?.let { parts += formatBreakdown(context, it) }
        formatMetrics(context, usage)?.let { parts += it }
        return if (parts.isEmpty()) null else parts.joinToString("\n")
    }

    /**
     * Client-measured latency and request flags. Kept on a separate line from
     * token counts so an estimated or missing provider usage never hides them.
     */
    private fun formatMetrics(context: Context, usage: TokenUsage?): String? {
        if (usage == null) return null
        val parts = ArrayList<String>(4)
        val precise = usage.latency?.takeIf { it.valid() }
        if (precise != null) {
            formatLatency(context, precise).takeIf { it.isNotEmpty() }?.let { parts += it }
        } else {
            val latency = ArrayList<String>(8)
            usage.dnsMs?.let {
                latency += context.getString(R.string.chat_metric_dns, formatDuration(context, it))
            }
            usage.connectMs?.let {
                latency += context.getString(R.string.chat_metric_connect, formatDuration(context, it))
            }
            usage.tlsMs?.let {
                latency += context.getString(R.string.chat_metric_tls, formatDuration(context, it))
            }
            usage.requestBodyMs?.let {
                latency += context.getString(R.string.chat_metric_upload, formatDuration(context, it))
            }
            usage.responseHeadersMs?.let {
                latency += context.getString(R.string.chat_latency_legacy_headers, formatDuration(context, it))
            }
            usage.firstSseMs?.let {
                latency += context.getString(R.string.chat_latency_legacy_sse, formatDuration(context, it))
            }
            usage.firstTokenMs?.let {
                latency += context.getString(R.string.chat_latency_legacy_token, formatDuration(context, it))
            }
            usage.renderLatencyMs?.let {
                latency += context.getString(R.string.chat_latency_legacy_bind, formatDuration(context, it))
            }
            if (latency.isNotEmpty()) parts += context.getString(R.string.chat_latency_legacy) + "\n" + latency.joinToString(" · ")
        }
        usage.toolsEnabled?.let {
            parts += context.getString(
                if (it) R.string.chat_metric_tools_on else R.string.chat_metric_tools_off,
            )
        }
        if (usage.memoryLookups != null || usage.memoryProposals != null) {
            parts += context.getString(R.string.chat_metric_memory_calls,
                usage.memoryLookups ?: 0, usage.memoryProposals ?: 0)
        }
        usage.searchAttempted?.let {
            parts += context.getString(
                if (it) R.string.chat_metric_search_used else R.string.chat_metric_search_unused,
            )
        }
        usage.hasImages?.let {
            parts += context.getString(
                if (it) R.string.chat_metric_images_used else R.string.chat_metric_images_none,
            )
        }
        usage.protocol?.let { parts += protocolLabel(it) }
        val route = ArrayList<String>(5)
        usage.channel?.let {
            route += context.getString(R.string.chat_metric_channel, it)
        }
        usage.sessionFingerprint?.let {
            route += context.getString(R.string.chat_metric_session, it)
        }
        ChatUsageMath.cacheHitPercent(usage)?.let { percent ->
            val text = String.format(Locale.US, "%.0f", percent)
            route += context.getString(R.string.chat_metric_cache, text)
        }
        usage.upstreamMs?.let {
            route += context.getString(
                if (precise == null) R.string.chat_latency_reported else R.string.chat_latency_last_reported,
                formatDuration(context, it),
            )
        }
        usage.responseIdPrefix?.let {
            route += context.getString(if (precise == null) R.string.chat_metric_response else R.string.chat_latency_last_response, it)
        }
        if (route.isNotEmpty()) parts += route.joinToString(" · ")
        estimateCheck(context, usage)?.let { parts += it }
        return if (parts.isEmpty()) null else parts.joinToString("\n")
    }

    private fun formatLatency(context: Context, latency: com.lightchat.app.model.RequestLatency): String {
        val lines = ArrayList<String>()
        fun values(vararg metrics: Pair<Int, Long?>): String = metrics.mapNotNull { (label, ms) ->
            ms?.let { context.getString(label, formatDuration(context, it)) }
        }.joinToString(" · ")
        val turn = values(
            R.string.chat_latency_prepare to latency.prepareMs,
            R.string.chat_latency_queue to latency.queueMs,
            R.string.chat_latency_request_prepare to latency.requestPrepareMs,
            R.string.chat_latency_fit to latency.fitMs,
            R.string.chat_latency_turn_reasoning to latency.turnFirstReasoningMs,
            R.string.chat_latency_turn_answer to latency.turnFirstAnswerMs,
            R.string.chat_latency_reasoning_bind to latency.reasoningBindMs,
            R.string.chat_latency_reasoning_draw to latency.reasoningDrawMs,
            R.string.chat_latency_answer_bind to latency.answerBindMs,
            R.string.chat_latency_answer_draw to latency.answerDrawMs,
        )
        if (turn.isNotEmpty()) lines += turn
        if (latency.attempts.isNotEmpty()) lines += context.getString(R.string.chat_latency_attempt_info)
        for ((index, attempt) in latency.attempts.withIndex()) {
            val kind = when (attempt.kind) {
                com.lightchat.app.model.LatencyAttemptKind.INITIAL -> R.string.chat_latency_initial
                com.lightchat.app.model.LatencyAttemptKind.MODEL_CONTINUATION -> R.string.chat_latency_continuation
                com.lightchat.app.model.LatencyAttemptKind.SEARCH_FOLLOWUP -> R.string.chat_latency_search
                com.lightchat.app.model.LatencyAttemptKind.TOOL_FALLBACK -> R.string.chat_latency_tool_fallback
                com.lightchat.app.model.LatencyAttemptKind.USAGE_COMPATIBILITY -> R.string.chat_latency_usage_retry
            }
            val status = attempt.statusCode?.let { " · HTTP $it" }.orEmpty()
            lines += context.getString(R.string.chat_latency_attempt, index + 1, context.getString(kind)) + status
            val local = values(
                R.string.chat_latency_call to attempt.callAtMs,
                R.string.chat_latency_serialize to attempt.serializeMs,
                R.string.chat_latency_wait_admission to attempt.enqueueAfterSerializeMs,
                R.string.chat_metric_dns to attempt.dnsMs,
                R.string.chat_metric_connect to attempt.connectMs,
                R.string.chat_metric_tls to attempt.tlsMs,
                R.string.chat_metric_upload to attempt.requestBodyMs,
            )
            if (local.isNotEmpty()) lines += local
            val gap = attempt.responseHeadersMs?.let { header -> attempt.firstDataMs?.minus(header)?.takeIf { it >= 0 } }
            val remote = values(
                R.string.chat_latency_headers_end to attempt.responseHeadersMs,
                R.string.chat_latency_first_data to attempt.firstDataMs,
                R.string.chat_latency_after_headers to gap,
                R.string.chat_latency_first_reasoning to attempt.firstReasoningMs,
                R.string.chat_latency_first_answer to attempt.firstAnswerMs,
            )
            if (remote.isNotEmpty()) lines += remote
        }
        if (latency.omittedAttempts > 0) lines += context.getString(R.string.chat_latency_omitted, latency.omittedAttempts)
        return lines.joinToString("\n")
    }

    private fun estimateCheck(context: Context, usage: TokenUsage): String? {
        val estimated = usage.estimatedPromptTokens ?: return null
        val actual = usage.promptTokens ?: return null
        if (actual <= 0) return null
        val delta = ChatUsageMath.promptDeltaPercent(usage) ?: return null
        val text = String.format(Locale.US, "%+.1f%%", delta)
        val template = if (kotlin.math.abs(delta) >= 10.0) {
            R.string.chat_metric_estimate_warn
        } else {
            R.string.chat_metric_estimate
        }
        return context.getString(
            template,
            ChatUsageMath.formatNumber(estimated.toLong(), localeOf(context)),
            ChatUsageMath.formatNumber(actual.toLong(), localeOf(context)),
            text,
        )
    }

    private fun formatDuration(context: Context, milliseconds: Long): String {
        val ms = milliseconds.coerceAtLeast(0L)
        return if (ms < 1000L) {
            context.getString(R.string.chat_metric_ms, ms)
        } else {
            context.getString(
                R.string.chat_metric_seconds,
                String.format(Locale.US, "%.2f", ms / 1000.0),
            )
        }
    }

    private fun protocolLabel(protocol: String): String = when (protocol) {
        "OPENAI_CHAT_COMPLETIONS" -> "OpenAI Chat"
        "OPENAI_RESPONSES" -> "OpenAI Responses"
        "ANTHROPIC_MESSAGES" -> "Anthropic"
        "GEMINI_GENERATE_CONTENT" -> "Gemini"
        else -> protocol
    }

    /**
     * Formats the conversation-wide sum. Missing usage renders as a dash
     * rather than a misleading zero.
     */
    fun formatSessionUsage(context: Context, totals: TokenUsageTotals?): String {
        if (totals == null || !totals.hasAny) {
            return context.getString(R.string.chat_session_usage_none)
        }
        return context.getString(R.string.chat_session_usage, formatBreakdown(context, totals))
    }

    /** Formats `used / limit` plus optional estimated/default-limit markers. */
    fun formatContextUsage(context: Context, usage: ContextUsage): String {
        val locale = localeOf(context)
        if (usage.nextBudgetPresentation) {
            fun number(value: Int): String = ChatUsageMath.formatNumber(value.toLong(), locale)
            val lines = ArrayList<String>(3)
            val problem = usage.budgetProblem
            if (problem != null) {
                val label = context.getString(R.string.chat_context_budget_unavailable)
                lines += if (problem.isBlank()) label else "$label: $problem"
            } else {
                val body = context.getString(
                    R.string.chat_next_context_usage, number(usage.usedTokens), number(usage.limitTokens),
                )
                lines += body + if (usage.defaultLimit) context.getString(R.string.chat_context_default_suffix) else ""
            }
            val sourceDetails = ArrayList<String>(4)
            usage.requestedInputLimit?.let {
                sourceDetails += context.getString(R.string.chat_context_requested_cap, number(it))
            }
            usage.providerTotalLimit?.let {
                sourceDetails += context.getString(R.string.chat_context_provider_total, number(it))
            }
            usage.providerInputLimit?.let {
                sourceDetails += context.getString(R.string.chat_context_provider_input, number(it))
            }
            usage.reservedOutputTokens?.let {
                sourceDetails += context.getString(R.string.chat_context_output_reserve, number(it))
            }
            if (sourceDetails.isNotEmpty()) lines += sourceDetails.joinToString(" · ")
            usage.lastReportedPromptTokens?.let {
                lines += context.getString(R.string.chat_context_previous_prompt, number(it))
            }
            return lines.joinToString("\n")
        }
        val body = context.getString(
            R.string.chat_context_usage,
            ChatUsageMath.formatNumber(usage.usedTokens.toLong(), locale),
            ChatUsageMath.formatNumber(usage.limitTokens.toLong(), locale),
        )
        val suffix = buildString {
            if (usage.estimated) append(context.getString(R.string.chat_context_estimated_suffix))
            if (usage.defaultLimit) append(context.getString(R.string.chat_context_default_suffix))
        }
        return body + suffix
    }

    fun formatBreakdown(context: Context, totals: TokenUsageTotals): String {
        val locale = localeOf(context)
        val fields = ChatUsageMath.fields(totals)
        val parts = ArrayList<String>(fields.size)
        for (field in fields) {
            val value = when (field) {
                UsageField.INPUT -> totals.promptTokens
                UsageField.OUTPUT -> totals.completionTokens
                UsageField.REASONING -> totals.reasoningTokens
                UsageField.TOTAL -> totals.totalTokens
            }
            val formatted = ChatUsageMath.formatNumber(value, locale)
            parts.add(
                when (field) {
                    UsageField.INPUT -> context.getString(R.string.chat_usage_input, formatted)
                    UsageField.OUTPUT -> context.getString(R.string.chat_usage_output, formatted)
                    UsageField.REASONING -> context.getString(R.string.chat_usage_reasoning, formatted)
                    UsageField.TOTAL -> context.getString(R.string.chat_usage_total, formatted)
                },
            )
        }
        return parts.joinToString(" · ")
    }
}
