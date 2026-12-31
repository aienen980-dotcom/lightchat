package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.toJson
import com.lightchat.app.network.anthropic.AnthropicMessagesClient
import com.lightchat.app.network.gemini.GeminiGenerateContentClient
import com.lightchat.app.network.openai.OpenAIChatCompletionsClient
import com.lightchat.app.network.openai.OpenAIResponsesClient
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient

/** One image attached to a wire message, already encoded as base64. */
data class WireImage(
    val mimeType: String,
    val dataBase64: String,
)

data class WireMessage(
    val role: String,
    val content: String,
    /** Image parts for user messages; empty for text-only messages and system prompts. */
    val images: List<WireImage> = emptyList(),
    /** Tool calls issued by the assistant in this turn. */
    val toolCalls: List<WireToolCall> = emptyList(),
    /** For role="tool": the id of the assistant call this result answers. */
    val toolCallId: String? = null,
    /** For role="tool": the tool name (needed by protocols that match by name). */
    val toolName: String? = null,
    /** Actual same-round OpenAI Chat reasoning_content, used only in that tool continuation. */
    val openAiToolReasoning: String? = null,
)

/** A tool offered to the model for this request. */
data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

/** One tool invocation requested by the model. */
data class WireToolCall(
    val id: String,
    val name: String,
    val arguments: String,
    /** Optional actual provider-issued ID, distinct from synthetic local IDs. */
    val providerCallId: String? = null,
)

/** Data URL form used by OpenAI-style image content. */
internal fun WireImage.toDataUrl(): String = "data:$mimeType;base64,$dataBase64"

data class RemoteModel(
    val id: String,
    val displayName: String? = null,
    val ownedBy: String? = null,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    /** Normalized capability JSON, or null when the provider did not advertise any. */
    val capabilitiesJson: String? = null,
)

/**
 * Reads the OpenRouter-style capability fields that some OpenAI-compatible
 * model lists include:
 *
 * - `architecture.input_modalities`: `"image"` -> vision, `"file"` -> document
 * - `supported_parameters`: `"tools"` -> tools, `"reasoning"` -> reasoning
 *
 * Only fields actually present in the response are interpreted; everything
 * else stays unknown (null) rather than being guessed. Returns null when the
 * model entry carries neither field.
 */
internal fun JsonObject.openRouterCapabilitiesJson(): String? {
    val modalities = ((this["architecture"] as? JsonObject)?.get("input_modalities") as? JsonArray)
        ?.mapNotNullTo(LinkedHashSet()) { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        }
    val supportedParameters = (this["supported_parameters"] as? JsonArray)
        ?.mapNotNullTo(LinkedHashSet()) { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        }
    val capabilities = ModelCapabilities(
        vision = modalities?.contains("image"),
        document = modalities?.contains("file"),
        reasoning = supportedParameters?.contains("reasoning"),
        tools = supportedParameters?.contains("tools"),
    )
    return capabilities.toJson()
}

/** First positive integer among [keys], for model-list metadata across providers. */
internal fun JsonObject.positiveIntField(vararg keys: String): Int? {
    for (key in keys) {
        val value = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        if (value != null && value > 0) return value
    }
    return null
}

data class ConnectionTestResult(
    val ok: Boolean,
    val message: String,
    val latencyMs: Long? = null,
    val modelCount: Int? = null,
)

/** Anthropic requires an explicit output limit even when the user leaves it unset. */
internal const val ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS = 4096

data class ChatRequest(
    val profile: ApiProfile,
    val modelId: String,
    val messages: List<WireMessage>,
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
    /** Stable per-conversation identifier for provider routing/caching headers. */
    val conversationId: String? = null,
    /** Requested reasoning effort; AUTO leaves provider defaults untouched. */
    val thinkingLevel: ThinkingLevel = ThinkingLevel.AUTO,
    /** Tools the model may call in this turn. */
    val tools: List<ToolSpec> = emptyList(),
    /** When true, require the model to issue at least one tool call. */
    val requireToolCall: Boolean = false,
    /** Nucleus sampling cutoff (top_p); null leaves the provider default. */
    val topP: Double? = null,
    /** Ask streaming clients to emit [ChatEvent.FirstChunk] for latency metrics. */
    val trackTimings: Boolean = false,
    /** Optional listener recording DNS/connect/TLS/upload/header phases for this turn. */
    val requestTrace: RequestTrace? = null,
    /** Process-local admission token; never serialized or sent as a provider parameter. */
    val dispatchPermit: DispatchPermit? = null,
    /** Local memory disclosure guard, checked at actual model HTTP admission. */
    val memoryPrivacy: com.lightchat.app.data.MemoryRequestGuard? = null,
)

enum class ChatErrorKind {
    AUTH,
    FORBIDDEN,
    NOT_FOUND,
    RATE_LIMIT,
    SERVER,
    TIMEOUT,
    NETWORK,
    INVALID_REQUEST,
    CONTEXT_LENGTH,
    UNSUPPORTED_PROTOCOL,
    UNKNOWN,
}

sealed interface ChatEvent {
    data object RequestStarted : ChatEvent

    /** A first dispatch was paused before any HTTP admission or RequestStarted. */
    data object DispatchPaused : ChatEvent

    /** First raw SSE payload arrived; emitted only when [ChatRequest.trackTimings] is set. */
    data object FirstChunk : ChatEvent

    data class TextDelta(val text: String) : ChatEvent

    data class ReasoningDelta(val text: String) : ChatEvent {
        // Distinct provenance from the visible reasoning text; legacy event
        // equality remains about display content. Only Chat Completions'
        // explicit reasoning_content string may supply this field.
        internal var openAiToolReasoning: String? = null
            private set
        internal constructor(text: String, reasoningContent: String?) : this(text) {
            openAiToolReasoning = reasoningContent
        }
    }

    data class SearchStarted(val query: String) : ChatEvent

    data class SearchResult(
        val title: String?,
        val url: String?,
        val snippet: String?,
    ) : ChatEvent

    data class Citation(
        val index: Int,
        val title: String?,
        val url: String?,
    ) : ChatEvent

    /** The model asked to run one or more tools; complete argument strings. */
    data class ToolCall(val calls: List<WireToolCall>) : ChatEvent

    data class UsageUpdated(val usage: TokenUsage) : ChatEvent

    data class Finish(val reason: String? = null) : ChatEvent

    data class Error(
        val kind: ChatErrorKind,
        val detail: String? = null,
        val httpCode: Int? = null,
        val retryable: Boolean = false,
        /** The response began but ended without a valid protocol completion. */
        val interrupted: Boolean = false,
    ) : ChatEvent
}

/**
 * Protocol router. Dispatches by the profile's stored protocol without altering
 * request/response semantics. [streamChat] reports failures through
 * [ChatEvent.Error] except for coroutine cancellation, which propagates.
 */
class ModelClientRouter(
    private val httpClient: OkHttpClient,
) {
    private val openAiChat = OpenAIChatCompletionsClient(httpClient)
    private val openAiResponses = OpenAIResponsesClient(httpClient)
    private val anthropic = AnthropicMessagesClient(httpClient)
    private val gemini = GeminiGenerateContentClient(httpClient)

    suspend fun testConnection(profile: ApiProfile): ConnectionTestResult {
        return when (profile.protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> openAiChat.testConnection(profile)
            ApiProtocol.OPENAI_RESPONSES -> openAiResponses.testConnection(profile)
            ApiProtocol.ANTHROPIC_MESSAGES -> anthropic.testConnection(profile)
            ApiProtocol.GEMINI_GENERATE_CONTENT -> gemini.testConnection(profile)
        }
    }

    suspend fun listModels(profile: ApiProfile): List<RemoteModel> {
        return when (profile.protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> openAiChat.listModels(profile)
            ApiProtocol.OPENAI_RESPONSES -> openAiResponses.listModels(profile)
            ApiProtocol.ANTHROPIC_MESSAGES -> anthropic.listModels(profile)
            ApiProtocol.GEMINI_GENERATE_CONTENT -> gemini.listModels(profile)
        }
    }

    fun streamChat(request: ChatRequest): Flow<ChatEvent> {
        return when (request.profile.protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> openAiChat.streamChat(request)
            ApiProtocol.OPENAI_RESPONSES -> openAiResponses.streamChat(request)
            ApiProtocol.ANTHROPIC_MESSAGES -> anthropic.streamChat(request)
            ApiProtocol.GEMINI_GENERATE_CONTENT -> gemini.streamChat(request)
        }
    }
}
