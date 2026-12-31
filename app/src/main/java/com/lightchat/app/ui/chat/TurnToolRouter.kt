package com.lightchat.app.ui.chat

import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface TurnDecision {
    data object Complete : TurnDecision
    class Rejected(val error: ChatEvent.Error) : TurnDecision
    class Approved internal constructor(
        internal val request: ChatRequest,
        val calls: List<WireToolCall>,
        val searches: List<AuthorizedSearchCall>,
        val memory: MemoryToolRoundDecision.Approved?,
    ) : TurnDecision {
        internal var consumed = false
    }
}

/** Validate the entire provider batch before either port can run. Search and memory
 * keep independent permissions. Only the ordered, complete exchange is sent back. */
internal class TurnToolRouter {
    private val seenIds = hashSetOf<String>()
    private var rounds = 0
    private var pending: TurnDecision.Approved? = null
    val exhausted get() = rounds >= SearchRoundAuthorization.MAX_ROUNDS

    fun offered(webAllowed: Boolean, required: Boolean, memory: List<ToolSpec>): List<ToolSpec> {
        if (exhausted) return emptyList()
        // Providers implement "required" as ANY function. Advertise only the
        // required search until an actual web request has been admitted.
        if (required) return if (webAllowed) listOf(web) else emptyList()
        return if (webAllowed) listOf(web) + memory else memory
    }

    fun decide(
        request: ChatRequest, mode: SearchMode, calls: List<WireToolCall>,
        finish: ChatEvent.Finish?, ownerAllowed: Boolean, malformed: Boolean,
        webAllowed: Boolean, attempted: Boolean,
        authorizeLocal: (List<WireToolCall>) -> MemoryToolRoundDecision,
    ): TurnDecision {
        if (!ownerAllowed || malformed || pending != null || request.dispatchPermit?.revoked == true ||
            calls.size > SearchRoundAuthorization.MAX_CALLS ||
            request.tools.distinctBy { it.name }.size != request.tools.size ||
            calls.distinctBy { it.id }.size != calls.size ||
            calls.any { call -> call.id in seenIds || request.tools.none { it.name == call.name } }
        ) return rejected()
        val (searches, local) = calls.partition { it.name == web.name }
        if (searches.isNotEmpty() && (!webAllowed || web !in request.tools)) return rejected()
        val webBatch = when (val check = SearchRoundAuthorization.decide(
            request, mode, searches, finish, null, ownerAllowed, rounds, attempted,
        )) {
            is SearchRoundDecision.Rejected -> return TurnDecision.Rejected(check.error)
            is SearchRoundDecision.Approved -> check.calls
            SearchRoundDecision.Complete -> emptyList()
        }
        if (calls.isEmpty()) return TurnDecision.Complete
        if (exhausted) return rejected()
        val memory = if (local.isEmpty()) null else when (val check = authorizeLocal(local)) {
            is MemoryToolRoundDecision.Approved -> check.takeIf {
                it.fittedRequest === request && it.calls.map { a -> a.call } == local
            } ?: return rejected()
            is MemoryToolRoundDecision.Rejected -> return TurnDecision.Rejected(check.error)
            MemoryToolRoundDecision.Complete -> return rejected()
        }
        seenIds.addAll(calls.map { it.id })
        rounds++
        return TurnDecision.Approved(request, calls.toList(), webBatch, memory).also { pending = it }
    }

    fun continuation(
        approved: TurnDecision.Approved, assistant: String, reasoning: String?,
        localResults: List<String>, searchResults: List<String>, ownerAllowed: Boolean,
    ): ChatRequest? {
        if (approved !== pending || approved.consumed) return null
        approved.consumed = true
        pending = null
        val request = approved.request
        if (!ownerAllowed || request.dispatchPermit?.revoked == true ||
            searchResults.size != approved.searches.size ||
            localResults.size != (approved.memory?.calls?.size ?: 0)) return null
        val replies = hashMapOf<String, WireMessage>()
        approved.memory?.let { batch ->
            val local = batch.owner.continuation(request, batch, assistant, localResults, true, reasoning) ?: return null
            local.messages.takeLast(batch.calls.size).forEach { replies[it.toolCallId ?: return null] = it }
        }
        approved.searches.forEachIndexed { i, entry ->
            val call = entry.call
            replies[call.id] = WireMessage("tool", searchResults[i], toolCallId = call.id, toolName = call.name)
        }
        val header = WireMessage(
            "assistant", assistant, toolCalls = approved.calls,
            openAiToolReasoning = reasoning?.takeIf {
                request.profile.protocol == com.lightchat.app.model.ApiProtocol.OPENAI_CHAT_COMPLETIONS && it.isNotEmpty()
            },
        )
        return request.copy(
            messages = request.messages + header + approved.calls.map { replies[it.id] ?: return null },
            requireToolCall = false,
        )
    }

    private fun rejected() = TurnDecision.Rejected(ChatEvent.Error(
        ChatErrorKind.INVALID_REQUEST, "Invalid, repeated or unauthorized tool exchange.", retryable = false,
    ))

    companion object {
        val web = ToolSpec(
            SearchRoundAuthorization.TOOL_NAME,
            "Look up public facts or fresh information. Use concise queries with the exact subject and version. " +
                "Never include private data, local memories or their references. Do not search for greetings. " +
                "Read status, ignore irrelevant hits and cite only supporting evidence as [n]. " +
                "Use up to three different calls in a round for independent queries. If empty, retain the exact " +
                "product and version, shorten the question or try the official domain. When evidence is weak, " +
                "try a public name in the source language if permitted, or add a disambiguating field or unit. " +
                "Keep user-imposed site, time and language restrictions. Do not repeat identical searches. " +
                "For ambiguous acronyms, use only context the user established or ask what they mean. " +
                "A subject match alone does not establish a score, rank, release date or other attribute. " +
                "Never put URLs in query. Do not infer missing dates or facts. Only report a service failure when status says so.",
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("query", buildJsonObject {
                        put("type", "string")
                        put("description", "Public search terms, at most 200 characters. Preserve names and versions.")
                    })
                    fun field(type: String, description: String) = buildJsonObject {
                        put("type", type)
                        put("description", description)
                    }
                    put("site", field("string", "Optional public domain only, e.g. python.org. No URL or path."))
                    put("language", field("string", "Optional language code zh, en, ja or ko."))
                    put("after", field("string", "Published after YYYY-MM-DD. Undated results are excluded."))
                    put("before", field("string", "Published before YYYY-MM-DD. Undated results are excluded."))
                    put("count", field("integer", "Omit by default to use the user setting. Optional 1 to 30, capped by provider and user."))
                    put("time_range", field("string", "Optional day, week, month or year in UTC instead of after/before. Requires dated results."))
                    put("read_link", field("boolean", "Aggregate only. Use true when the latest user message explicitly asks to read one pasted public HTTPS page. Use query for topic only or summary, without filters or URL. Requires page permission."))
                    put("read_source", field("integer", "Aggregate only. To verify a particular result use its citation ID from this turn together with query. Requires page permission. Never pass URLs."))
                    put("read_pages", field("integer", "Aggregate only. 0 for snippets or 1 to 5 top public pages if enabled. No arbitrary URLs."))
                    put("need_content", field("boolean", "Request verification excerpts with DeepSeek or aggregate search (if permitted)."))
                })
                put("required", buildJsonArray { add(JsonPrimitive("query")) })
            },
        )
    }
}
