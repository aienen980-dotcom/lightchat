package com.lightchat.app.ui.chat

import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.network.search.SearchFilters
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class AuthorizedSearchCall(
    val call: WireToolCall, val query: String, val filters: SearchFilters = SearchFilters(),
    private val relativeDates: Boolean = false,
    val readLink: Boolean = false,
) {
    /** Only the local UTC clock supplies relative bounds. Keep checking every
     * free-form date and domain for grounding when memory is in context. */
    fun containsUngroundedFilters(userText: String?): Boolean {
        val terms = if (relativeDates) listOfNotNull(filters.site)
            else listOfNotNull(filters.site, filters.after?.toString(), filters.before?.toString())
        return terms.any { !userText.orEmpty().contains(it, ignoreCase = true) }
    }

    override fun toString(): String = "AuthorizedSearchCall(redacted)"
}

internal sealed interface SearchRoundDecision {
    data object Complete : SearchRoundDecision
    data class Approved(val calls: List<AuthorizedSearchCall>) : SearchRoundDecision
    data class Rejected(val error: ChatEvent.Error) : SearchRoundDecision
}

/**
 * Only an entirely valid exchange in an actual offered round may authorize
 * external search. A tool name returned by an untrusted provider is not a grant.
 */
internal object SearchRoundAuthorization {
    const val TOOL_NAME = "web_search"
    const val MAX_ROUNDS = 3
    const val MAX_CALLS = 3
    const val MAX_QUERY_CHARS = 200

    // Scan the bounded, flat object before JSON decoding. A map decoder on
    // its own silently accepts duplicate keys. Never allow arbitrary extras.
    private val member = Regex(
        """\s*"(query|site|language|after|before|count|need_content|max_results|read_pages|read_source|read_link|time_range)"\s*:\s*(?:"(?:[^"\\\x00-\x1F]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"|\d+|true|false)\s*([,}])""",
    )

    internal fun parse(call: WireToolCall): AuthorizedSearchCall? {
        if (call.arguments.length > 2048) return null
        val raw = call.arguments.trim()
        if (!raw.startsWith('{')) return null
        val keys = mutableSetOf<String>()
        var pos = 1
        while (true) {
            val m = member.matchAt(raw, pos) ?: return null
            if (!keys.add(m.groupValues[1])) return null
            pos = m.range.last + 1
            if (m.groupValues[2] == "}") break
        }
        if (pos != raw.length) return null
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        fun string(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { text -> text.none(Char::isISOControl) }?.trim()
        val query = string("query")?.takeIf {
            it.isNotEmpty() && it.length <= MAX_QUERY_CHARS && it.none(Char::isISOControl)
        } ?: return null
        val site = if ("site" in keys) string("site")?.lowercase()?.takeIf { SearchFilters.validSite(it) }
            ?: return null else null
        val language = if ("language" in keys) string("language")?.lowercase()?.takeIf { it in SearchFilters.languages }
            ?: return null else null
        if ("time_range" in keys && ("after" in keys || "before" in keys)) return null
        val today = if ("time_range" in keys) java.time.LocalDate.now(java.time.ZoneOffset.UTC) else null
        val after = if (today != null) {
            when (string("time_range")) {
                "day" -> today.minusDays(1)
                "week" -> today.minusWeeks(1)
                "month" -> today.minusMonths(1)
                "year" -> today.minusYears(1)
                else -> return null
            }
        } else if ("after" in keys) string("after")?.let { SearchFilters.day(it) } ?: return null else null
        val before = today?.plusDays(1) ?: if ("before" in keys) string("before")?.let { SearchFilters.day(it) } ?: return null else null
        if (after != null && before != null && after >= before) return null
        if ("max_results" in keys && "count" in keys) return null
        val countKey = if ("max_results" in keys) "max_results" else "count"
        val count = if (countKey in keys) (obj[countKey] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.intOrNull?.takeIf { it in 1..30 } ?: return null else null
        val body = if ("need_content" in keys) (obj["need_content"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.booleanOrNull ?: return null else false
        val pages = if ("read_pages" in keys) (obj["read_pages"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.intOrNull?.takeIf { it in 0..5 } ?: return null else null
        if (pages != null && "need_content" in keys && (pages > 0) != body) return null
        val source = if ("read_source" in keys) (obj["read_source"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.intOrNull?.takeIf { it in 1..999999 } ?: return null else null
        val link = if ("read_link" in keys) (obj["read_link"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.booleanOrNull ?: return null else false
        if (link && (source != null || site != null || language != null || after != null || before != null ||
                query.contains("://") || '/' in query)) return null
        if ((source != null || link) && (pages != null && pages != 1 || "need_content" in keys && !body ||
                count != null && count != 1)) return null
        return AuthorizedSearchCall(call, query, SearchFilters(site, language, after, before, count, body, pages, source),
            relativeDates = today != null, readLink = link)
    }

    fun decide(
        request: ChatRequest,
        mode: SearchMode,
        calls: List<WireToolCall>,
        finish: ChatEvent.Finish?,
        error: ChatEvent.Error?,
        ownerAllowed: Boolean,
        completedToolRounds: Int,
        searchAttempted: Boolean,
    ): SearchRoundDecision {
        if (!ownerAllowed || request.dispatchPermit?.revoked == true) return rejected("The request permission was revoked.")
        if (error != null) return SearchRoundDecision.Rejected(error)
        if (calls.isEmpty()) {
            return if (mode == SearchMode.ON && !searchAttempted) {
                rejected("Required web search was not performed.")
            } else SearchRoundDecision.Complete
        }
        if (mode == SearchMode.OFF || request.tools.none { it.name == TOOL_NAME }) {
            return rejected("This request did not authorize web search.")
        }
        if (completedToolRounds !in 0 until MAX_ROUNDS || calls.size > MAX_CALLS) {
            return rejected("The web search tool limit was reached.")
        }
        val complete = when (request.profile.protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> finish?.reason in listOf("tool_calls", "function_call")
            ApiProtocol.OPENAI_RESPONSES -> finish?.reason == "stop"
            ApiProtocol.ANTHROPIC_MESSAGES -> finish?.reason == "tool_use"
            ApiProtocol.GEMINI_GENERATE_CONTENT -> finish?.reason == "stop"
        }
        if (!complete) return rejected("The model did not complete a valid tool exchange.")
        val ids = HashSet<String>()
        val approved = ArrayList<AuthorizedSearchCall>(calls.size)
        for (call in calls) {
            if (call.name != TOOL_NAME || call.id.isBlank() || call.id.length > 256 ||
                call.id.any { it.isISOControl() } || !ids.add(call.id)
            ) {
                return rejected("Invalid or unadvertised tool call.")
            }
            approved += parse(call) ?: return rejected("Invalid web search arguments.")
        }
        return SearchRoundDecision.Approved(approved)
    }

    private fun rejected(detail: String) = SearchRoundDecision.Rejected(
        ChatEvent.Error(ChatErrorKind.INVALID_REQUEST, detail = detail, retryable = false),
    )
}
