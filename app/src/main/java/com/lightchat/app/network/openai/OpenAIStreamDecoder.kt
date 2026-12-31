package com.lightchat.app.network.openai

import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.NetworkErrorMapper
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.network.jsonStringOrNull
import com.lightchat.app.network.malformedToolEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Result of feeding one SSE `data` payload to [OpenAIStreamDecoder.handle]. */
internal sealed interface StreamStep {
    data class Emit(val events: List<ChatEvent>) : StreamStep
    data class Done(val events: List<ChatEvent>) : StreamStep
    data object Ignore : StreamStep
}

/**
 * Decodes one OpenAI-compatible SSE `data:` payload (the JSON text after `data:`), keeping the
 * accumulated finish reason so `[DONE]` or a compatible finish_reason can complete the stream.
 */
internal class OpenAIStreamDecoder(private val secrets: List<String>) {
    var finishReason: String? = null
        private set
    var responseId: String? = null
        private set

    private var sawValidData = false
    private var sawToolCalls = false
    private var terminated = false
    private val pendingToolCalls = LinkedHashMap<Int, ToolCallBuilder>()

    private class ToolCallBuilder {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }

    private fun rejectBatch(): StreamStep.Done {
        terminated = true
        pendingToolCalls.clear()
        return StreamStep.Done(listOf(malformedToolEnvelope()))
    }

    // Names and arguments can arrive in different deltas. Only a complete
    // batch is eligible for release when the provider marks the round done.
    private fun takeToolCalls(): List<WireToolCall>? {
        if (pendingToolCalls.isEmpty()) return emptyList()
        val calls = pendingToolCalls.entries.sortedBy { it.key }.map { (index, builder) ->
            if (builder.name.isBlank()) return null
            WireToolCall(
                id = builder.id.ifBlank { "call_$index" },
                name = builder.name,
                arguments = builder.arguments.toString().ifBlank { "{}" },
            )
        }
        pendingToolCalls.clear()
        return calls
    }

    fun handle(data: String): StreamStep {
        if (terminated) return StreamStep.Ignore
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return StreamStep.Ignore
        if (trimmed == "[DONE]") {
            terminated = true
            // A stream that never delivered a readable chunk (only garbage and/or [DONE]) is a
            // malformed completion, not a successful empty answer.
            val events = ArrayList<ChatEvent>(2)
            val calls = takeToolCalls() ?: return rejectBatch()
            if (calls.isNotEmpty()) events += ChatEvent.ToolCall(calls)
            events += if (sawValidData) {
                ChatEvent.Finish(finishReason)
            } else {
                ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The server returned an empty or unreadable response",
                    retryable = false,
                )
            }
            return StreamStep.Done(events)
        }

        val root = try {
            Json.parseToJsonElement(trimmed) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return StreamStep.Ignore
        captureResponseId(root)

        NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { error ->
            terminated = true
            return StreamStep.Done(listOf(error))
        }

        val events = ArrayList<ChatEvent>(3)
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        var sawFinishReason = false
        if (choice != null) {
            val delta = (choice["delta"] as? JsonObject) ?: (choice["message"] as? JsonObject)
            if (delta != null) {
                val explicitReasoning = (delta["reasoning_content"] as? JsonPrimitive)
                    ?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }
                val reasoning = visibleReasoning(delta)
                if (reasoning.isNotEmpty()) events += ChatEvent.ReasoningDelta(reasoning, explicitReasoning)
                val text = extractTextParts(delta["content"])
                if (text.isNotEmpty()) events += ChatEvent.TextDelta(text)
                val toolDeltas = delta["tool_calls"] as? JsonArray
                if (toolDeltas != null) {
                    for ((position, element) in toolDeltas.withIndex()) {
                        val call = element as? JsonObject ?: return rejectBatch()
                        val index = (call["index"] as? JsonPrimitive)?.contentOrNull
                            ?.toIntOrNull() ?: position
                        val builder = pendingToolCalls.getOrPut(index) { ToolCallBuilder() }
                        (call["id"] as? JsonPrimitive)?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                            ?.let { builder.id = it }
                        val function = call["function"] as? JsonObject
                        (function?.get("name") as? JsonPrimitive)?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                            ?.let { builder.name = it }
                        (function?.get("arguments") as? JsonPrimitive)?.contentOrNull
                            ?.let { builder.arguments.append(it) }
                        sawToolCalls = true
                    }
                }
            }
            val reason = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
            if (!reason.isNullOrBlank()) {
                finishReason = reason
                sawFinishReason = true
                val calls = takeToolCalls() ?: return rejectBatch()
                if (calls.isNotEmpty()) events += ChatEvent.ToolCall(calls)
            }
        }
        usageFrom(root)?.let { usage -> events += ChatEvent.UsageUpdated(usage) }
        if (events.isNotEmpty() || sawFinishReason || sawToolCalls) {
            sawValidData = true
        }
        return if (events.isEmpty()) StreamStep.Ignore else StreamStep.Emit(events)
    }

    private fun captureResponseId(root: JsonObject) {
        if (responseId != null) return
        responseId = sequenceOf("id", "request_id", "response_id")
            .mapNotNull { root.jsonStringOrNull(it) }
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
    }

    /**
     * A compatible server may end the body after finish_reason without a `[DONE]` marker.
     * Ordinary EOF after a delta does not attest completion: retain forwarded events and
     * report an interruption instead of releasing uncommitted tool arguments.
     */
    fun eofEvents(): List<ChatEvent> {
        if (terminated) return emptyList()
        terminated = true
        pendingToolCalls.clear()
        return listOf(
            when {
                // Completed tool calls were already emitted with the finish_reason frame.
                finishReason != null -> ChatEvent.Finish(finishReason)
                sawValidData -> ChatEvent.Error(
                    kind = ChatErrorKind.NETWORK,
                    detail = "The response stream ended before completion",
                    retryable = true,
                    interrupted = true,
                )
                else -> ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The server returned an empty or unreadable response",
                    retryable = false,
                )
            },
        )
    }
}

/**
 * Non-streaming response parser: used by tests and as a fallback when a server answers a
 * `stream=true` request with a plain JSON completion.
 */
internal object OpenAIResponseDecoder {
    fun parse(body: String, secrets: List<String>): List<ChatEvent> {
        val root = try {
            Json.parseToJsonElement(body.trim()) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return listOf(
            ChatEvent.Error(
                kind = ChatErrorKind.UNKNOWN,
                detail = "The server returned an unreadable response",
                retryable = false,
            )
        )

        NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { error -> return listOf(error) }

        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: return listOf(
                ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The server response contained no choices",
                    retryable = false,
                )
            )

        val events = ArrayList<ChatEvent>(3)
        val message = (choice["message"] as? JsonObject) ?: (choice["delta"] as? JsonObject)
        if (message != null) {
            val explicitReasoning = (message["reasoning_content"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }
            val reasoning = visibleReasoning(message)
            if (reasoning.isNotEmpty()) events += ChatEvent.ReasoningDelta(reasoning, explicitReasoning)
            val text = extractTextParts(message["content"])
            if (text.isNotEmpty()) events += ChatEvent.TextDelta(text)
            val toolCalls = message["tool_calls"] as? JsonArray
            if (toolCalls != null) {
                val calls = toolCalls.mapIndexed { index, element ->
                    val call = element as? JsonObject ?: return listOf(malformedToolEnvelope())
                    val function = call["function"] as? JsonObject ?: return listOf(malformedToolEnvelope())
                    val name = (function["name"] as? JsonPrimitive)?.contentOrNull
                        ?.takeIf { it.isNotBlank() } ?: return listOf(malformedToolEnvelope())
                    WireToolCall(
                        id = (call["id"] as? JsonPrimitive)?.contentOrNull
                            ?.takeIf { it.isNotBlank() } ?: "call_$index",
                        name = name,
                        arguments = (function["arguments"] as? JsonPrimitive)?.contentOrNull
                            ?.takeIf { it.isNotBlank() } ?: "{}",
                    )
                }
                if (calls.isNotEmpty()) events += ChatEvent.ToolCall(calls)
            }
        }
        usageFrom(root)?.let { usage -> events += ChatEvent.UsageUpdated(usage) }
        val reason = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
        events += ChatEvent.Finish(reason?.takeIf { it.isNotBlank() })
        return events
    }
}

/**
 * Public provider text only. Prefer the established fields to avoid echoing
 * equivalent detail objects twice; typed encrypted/redacted data, signatures
 * and unknown detail types are never displayed or replayed.
 */
private fun visibleReasoning(message: JsonObject): String =
    extractTextParts(message["reasoning_content"])
        .ifEmpty { extractTextParts(message["reasoning"]) }
        .ifEmpty {
            buildString {
                val details = message["reasoning_details"] as? JsonArray ?: return@buildString
                for (element in details) {
                    val detail = element as? JsonObject ?: continue
                    val key = when (detail.jsonStringOrNull("type")) {
                        "reasoning.text" -> "text"
                        "reasoning.summary" -> "summary"
                        else -> continue
                    }
                    (detail[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.let { append(it) }
                }
            }
        }

/** Extracts text from a string or a content-part array (OpenAI chat / Responses style). */
internal fun extractTextParts(element: JsonElement?): String = when (element) {
    is JsonPrimitive -> if (element.isString) element.contentOrNull.orEmpty() else ""
    is JsonArray -> buildString {
        for (part in element) {
            when (part) {
                is JsonPrimitive -> if (part.isString) append(part.contentOrNull.orEmpty())
                is JsonObject -> part.jsonStringOrNull("text")?.let(::append)
                else -> Unit
            }
        }
    }
    is JsonObject -> element.jsonStringOrNull("text").orEmpty()
    else -> ""
}

/** Parses a `usage` object, including DeepSeek-style `completion_tokens_details.reasoning_tokens`. */
internal fun usageFrom(root: JsonObject): TokenUsage? {
    val usage = root["usage"] as? JsonObject ?: return null
    fun intOf(name: String): Int? =
        (usage[name] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    val details = usage["completion_tokens_details"] as? JsonObject
    val reasoning = (details?.get("reasoning_tokens") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        ?: intOf("reasoning_tokens")
    val promptDetails = usage["prompt_tokens_details"] as? JsonObject
    val cached = (promptDetails?.get("cached_tokens") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        ?: intOf("prompt_cache_hit_tokens")
    val prompt = intOf("prompt_tokens")
    val completion = intOf("completion_tokens")
    val total = intOf("total_tokens")
    if (prompt == null && completion == null && total == null && reasoning == null && cached == null) {
        return null
    }
    return TokenUsage(
        promptTokens = prompt,
        completionTokens = completion,
        totalTokens = total,
        reasoningTokens = reasoning,
        cachedTokens = cached,
    )
}
