package com.lightchat.app.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Wire protocols LightChat can speak. Only protocols marked [implemented] are
 * offered in the UI; the remaining entries reserve stable storage names for
 * later phases and must never be presented as working.
 */
enum class ApiProtocol(
    val displayName: String,
    val implemented: Boolean = false,
) {
    OPENAI_CHAT_COMPLETIONS("OpenAI Chat Completions", implemented = true),
    OPENAI_RESPONSES("OpenAI Responses", implemented = true),
    ANTHROPIC_MESSAGES("Anthropic Messages", implemented = true),
    GEMINI_GENERATE_CONTENT("Gemini GenerateContent", implemented = true),
    ;

    companion object {
        val implementedValues: List<ApiProtocol> = entries.filter { it.implemented }

        fun fromStoredName(value: String?): ApiProtocol =
            entries.firstOrNull { it.name == value } ?: OPENAI_CHAT_COMPLETIONS
    }
}

enum class Role { USER, ASSISTANT, SYSTEM }

enum class MessageStatus {
    PENDING,
    STREAMING,
    COMPLETED,
    CANCELLED,
    FAILED,
    INTERRUPTED,
}

enum class ModelSource { REMOTE, MANUAL }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * API connection configuration. [apiKey] is only populated in memory for
 * network calls; it is never written to the database directly.
 */
data class ApiProfile(
    val id: String = "",
    val name: String = "",
    val protocol: ApiProtocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS,
    val baseUrl: String = "",
    val apiKey: String? = null,
    val hasApiKey: Boolean = false,
    val allowInsecureHttp: Boolean = false,
    val customHeaders: Map<String, String> = emptyMap(),
    val defaultModelId: String? = null,
    val timeoutSeconds: Int = 60,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

data class ModelInfo(
    val profileId: String,
    val modelId: String,
    val displayName: String? = null,
    val source: ModelSource = ModelSource.MANUAL,
    val capabilitiesJson: String? = null,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
)

/**
 * Capabilities a model may advertise. Every field is nullable on purpose:
 * `null` means "unknown" and must never be treated as a definite `false`.
 * Only an explicit `false` is a known limitation (used to gate image input).
 */
@Serializable
data class ModelCapabilities(
    val vision: Boolean? = null,
    val document: Boolean? = null,
    val reasoning: Boolean? = null,
    val search: Boolean? = null,
    val tools: Boolean? = null,
    val streaming: Boolean? = null,
    val embedding: Boolean? = null,
    /** Explicit provider-advertised limits with known input vs total semantics. */
    val providerInputTokenLimit: Int? = null,
    val providerTotalContextTokenLimit: Int? = null,
)

private val capabilitiesCodec = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}

/**
 * Parses [ModelInfo.capabilitiesJson]. Missing, blank, malformed or wrongly
 * typed JSON all degrade to an empty [ModelCapabilities] (everything unknown);
 * unknown future keys are ignored.
 */
fun ModelInfo.capabilities(): ModelCapabilities {
    val raw = capabilitiesJson?.trim().orEmpty()
    if (raw.isEmpty()) return ModelCapabilities()
    return try {
        capabilitiesCodec.decodeFromString(ModelCapabilities.serializer(), raw)
    } catch (failure: SerializationException) {
        ModelCapabilities()
    } catch (failure: IllegalArgumentException) {
        ModelCapabilities()
    }
}

/**
 * Serializes known capabilities as a JSON object, omitting unknown (null)
 * fields. An entirely empty capability set is stored as SQL NULL.
 */
fun ModelCapabilities.toJson(): String? {
    if (this == ModelCapabilities()) return null
    return try {
        capabilitiesCodec.encodeToString(ModelCapabilities.serializer(), this)
    } catch (failure: SerializationException) {
        null
    }
}

data class Conversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val activeLeafId: String? = null,
    val profileId: String? = null,
    val modelId: String? = null,
)

@Serializable
data class TokenUsage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
    val reasoningTokens: Int? = null,
    /** Client-measured time from request dispatch to the first SSE event. */
    val firstSseMs: Long? = null,
    /** Client-measured time from request dispatch to the first streamed token. */
    val firstTokenMs: Long? = null,
    /** Client-measured time from the first streamed token to on-screen binding. */
    val renderLatencyMs: Long? = null,
    /** DNS resolution duration in milliseconds. */
    val dnsMs: Long? = null,
    /** TCP connect duration (excluding TLS) in milliseconds. */
    val connectMs: Long? = null,
    /** TLS handshake duration in milliseconds. */
    val tlsMs: Long? = null,
    /** Request body upload duration in milliseconds. */
    val requestBodyMs: Long? = null,
    /** Time from request dispatch to the first response header, in milliseconds. */
    val responseHeadersMs: Long? = null,
    val toolsEnabled: Boolean? = null,
    val searchAttempted: Boolean? = null,
    val hasImages: Boolean? = null,
    val protocol: String? = null,
    val cachedTokens: Int? = null,
    val channel: String? = null,
    val sessionFingerprint: String? = null,
    val responseIdPrefix: String? = null,
    val upstreamMs: Long? = null,
    val estimatedPromptTokens: Int? = null,
    val promptDeltaTokens: Int? = null,
    val promptDeltaPercent: Double? = null,
    /** Optional precise client-side attempt and presentation timing; absent in older history. */
    val latency: RequestLatency? = null,
    /** Local diagnostics only. No queries, retrieved content or proposal text. */
    val memoryLookups: Int? = null,
    val memoryProposals: Int? = null,
)

data class MessageNode(
    val id: String,
    val conversationId: String,
    val parentId: String?,
    val role: Role,
    val content: String = "",
    val reasoningContent: String? = null,
    val modelId: String? = null,
    val profileId: String? = null,
    val status: MessageStatus = MessageStatus.COMPLETED,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val usage: TokenUsage? = null,
    val finishReason: String? = null,
    val errorInfo: String? = null,
    val attachmentIds: List<String> = emptyList(),
)

/**
 * Metadata for an imported image attachment. The bytes live in app-private
 * storage at [localPath]; the database only holds this row and the owning
 * message's id list.
 */
data class Attachment(
    val id: String,
    val conversationId: String,
    val messageId: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val localPath: String,
    val createdAt: Long,
)

/**
 * Per-conversation sampling and context controls. Every field is optional:
 * null means "use the provider/model default" (context and message limits
 * also fall back to the automatic budget derived from the model window).
 */
@Serializable
data class GenerationParams(
    val temperature: Double? = null,
    val topP: Double? = null,
    val maxOutputTokens: Int? = null,
    val contextLimit: Int? = null,
    val maxMessages: Int? = null,
) {
    companion object {
        // Leave both limits automatic until the model reports capabilities or the
        // user sets a cap. Persisted per-conversation overrides remain authoritative.
        fun newConversationDefaults(): GenerationParams = GenerationParams(temperature = 1.0)
    }

    val isEmpty: Boolean
        get() = temperature == null &&
            topP == null &&
            maxOutputTokens == null &&
            contextLimit == null &&
            maxMessages == null
}
