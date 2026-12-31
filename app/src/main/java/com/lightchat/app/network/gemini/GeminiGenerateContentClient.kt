package com.lightchat.app.network.gemini

import com.lightchat.app.network.readBoundedModelJson
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.toJson
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.MODEL_STREAM_EVENT_BUFFER
import com.lightchat.app.network.ModelStreamIngressInterceptor
import com.lightchat.app.network.ModelStreamDelivery
import com.lightchat.app.network.isModelStreamFrameLimitFailure
import com.lightchat.app.network.modelStreamFrameLimitError
import com.lightchat.app.network.closeModelStreamFailureResponse
import com.lightchat.app.network.hasGuardedToolsOnWire
import com.lightchat.app.network.validToolEnvelope
import com.lightchat.app.network.malformedToolEnvelope
import com.lightchat.app.network.DispatchOutcome
import com.lightchat.app.network.dispatchModelIfAllowed
import com.lightchat.app.network.memoryPrivacyDeniedError
import com.lightchat.app.network.ConnectionTestResult
import com.lightchat.app.network.EndpointUrl
import com.lightchat.app.network.ModelClientException
import com.lightchat.app.network.NetworkErrorMapper
import com.lightchat.app.network.OpenCodeSession
import com.lightchat.app.network.RemoteModel
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.network.jsonStringOrNull
import com.lightchat.app.network.positiveIntField
import com.lightchat.app.network.withRequestTrace
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

/**
 * Gemini GenerateContent protocol client.
 *
 * The API key is sent only through the `x-goog-api-key` header. It is never placed in a
 * URL, a path segment, or a query parameter.
 */
internal class GeminiGenerateContentClient(private val baseClient: OkHttpClient) {

    fun streamChat(request: ChatRequest): Flow<ChatEvent> = callbackFlow {
        val delivery = ModelStreamDelivery(this)
        val secrets = secretsOf(request.profile)
        val baseClient = clientFor(request.profile, streaming = true)
        var closed = false
        var terminal = false
        var responseOpenedAsSse = false
        var eventSource: EventSource? = null
        val decoder = GeminiStreamDecoder(
            secrets, request.messages.flatMap { it.toolCalls }.mapTo(HashSet()) { it.id },
            strictTools = request.hasGuardedToolsOnWire(),
        )

        fun finishAll(events: List<ChatEvent>) {
            if (closed) return
            closed = true
            for (event in events) {
                if (!delivery.send(event)) break
            }
            close()
        }

        fun mapSseFailure(failure: Throwable?, response: Response?): ChatEvent.Error {
            if (response != null) {
                val isSse = responseOpenedAsSse || response.header("Content-Type")
                    ?.substringBefore(';')?.trim()?.equals("text/event-stream", ignoreCase = true) == true
                try {
                    if (!response.isSuccessful) {
                        return NetworkErrorMapper
                            .mapHttp(response.code, readErrorBody(response), secrets)
                            .toChatError()
                    }
                    if (!isSse) return mapNonSseResponse(response, decoder, secrets)
                    // A transport error on a real SSE stream carries a
                    // successful response whose body is intentionally stripped
                    // by EventSource. Never try the JSON fallback or read it.
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (unreadable: Exception) {
                    return NetworkErrorMapper.mapThrowable(failure ?: unreadable, secrets).toChatError()
                } finally {
                    closeModelStreamFailureResponse(response)
                }
            }
            val problem = failure ?: IOException("SSE connection failed")
            if (problem is CancellationException) {
                return ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The request was cancelled",
                    retryable = false,
                )
            }
            val mapped = NetworkErrorMapper.mapThrowable(problem, secrets)
            return ChatEvent.Error(
                kind = mapped.kind,
                httpCode = mapped.httpCode,
                detail = mapped.detail,
                retryable = mapped.retryable,
            )
        }

        val attempt = request.requestTrace?.forAttempt()
        val httpRequest = try {
            buildChatRequest(request).also { attempt?.noteSerialized() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            finishAll(listOf(failure.toStartErrorEvent(secrets)))
            awaitClose { }
            return@callbackFlow
        }

        val client = baseClient.withRequestTrace(attempt)
        val firstChunkSent = java.util.concurrent.atomic.AtomicBoolean(false)
        var responseIdNoted = false
        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                responseOpenedAsSse = true
                attempt?.noteResponse(response)
            }

            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String,
            ) {
                if (terminal || closed) return
                if (data.isNotEmpty()) attempt?.noteData()
                if (request.trackTimings && data.isNotEmpty() &&
                    firstChunkSent.compareAndSet(false, true)
                ) {
                    if (!delivery.send(ChatEvent.FirstChunk)) return
                }
                val step = try {
                    decoder.handle(data)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    finishAll(listOf(unparseableStreamError()))
                    return
                }
                if (!responseIdNoted) {
                    decoder.responseId?.let { captured ->
                        responseIdNoted = true
                        attempt?.noteResponseId(captured)
                    }
                }
                when (step) {
                    is GeminiStreamStep.Emit -> {
                        for (event in step.events) {
                            if (terminal || closed) return
                            attempt?.noteEvent(event)
                            if (!delivery.send(event)) return
                        }
                    }
                    is GeminiStreamStep.Done -> {
                        if (terminal || closed) return
                        terminal = true
                        step.events.forEach { attempt?.noteEvent(it) }
                        finishAll(step.events)
                    }
                    GeminiStreamStep.Ignore -> Unit
                }
            }

            override fun onClosed(eventSource: EventSource) {
                if (terminal || closed) return
                val events = try {
                    decoder.eofEvents()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    listOf(unparseableStreamError())
                }
                terminal = true
                finishAll(events)
            }

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?,
            ) {
                if (terminal || closed) {
                    closeModelStreamFailureResponse(response)
                    return
                }
                val error = if (isModelStreamFrameLimitFailure(t)) {
                    closeModelStreamFailureResponse(response)
                    modelStreamFrameLimitError()
                } else mapSseFailure(t, response)
                terminal = true
                finishAll(listOf(error))
            }
        }

        val admission = try {
            dispatchModelIfAllowed(request, httpRequest.url) {
                // Emit sending only for an admitted dispatch, not a revoked owner.
                if (trySend(ChatEvent.RequestStarted).isFailure) null
                else {
                    attempt?.noteEnqueue()
                    EventSources.createFactory(client).newEventSource(httpRequest, listener)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            finishAll(
                listOf(
                    ChatEvent.Error(
                        kind = ChatErrorKind.UNKNOWN,
                        detail = "The request could not be started",
                        retryable = false,
                    )
                )
            )
            awaitClose { }
            return@callbackFlow
        }
        val source = when (admission) {
            is DispatchOutcome.Opened -> admission.value
            DispatchOutcome.Paused -> {
                finishAll(listOf(ChatEvent.DispatchPaused))
                return@callbackFlow
            }
            DispatchOutcome.MemoryDenied -> {
                finishAll(listOf(memoryPrivacyDeniedError()))
                return@callbackFlow
            }
            DispatchOutcome.Revoked, DispatchOutcome.NotOpened -> {
                finishAll(emptyList())
                return@callbackFlow
            }
        }
        eventSource = source
        try {
            awaitClose {
                delivery.stopWaiting()
                eventSource?.cancel()
            }
        } finally {
            delivery.stopWaiting()
            eventSource?.cancel()
        }
    }.buffer(MODEL_STREAM_EVENT_BUFFER)

    suspend fun listModels(profile: ApiProfile): List<RemoteModel> {
        val secrets = secretsOf(profile)
        val client = clientFor(profile, streaming = false)
        val models = ArrayList<RemoteModel>()
        val seenIds = HashSet<String>()
        val seenTokens = HashSet<String>()
        var pageToken: String? = null
        var page = 0
        while (page < MAX_MODEL_PAGES) {
            page++
            val request = buildModelsRequest(profile, pageToken)
            val result = client.newCall(request).awaitResponse(secrets) { response ->
                parseModelsPage(response, secrets)
            }
            for (model in result.models) {
                if (seenIds.add(model.id)) {
                    models += model
                }
            }
            val nextToken = result.nextPageToken?.trim()?.takeIf { it.isNotEmpty() } ?: break
            if (!seenTokens.add(nextToken)) break
            pageToken = nextToken
        }
        return models
    }

    suspend fun testConnection(profile: ApiProfile): ConnectionTestResult {
        val startedAt = System.nanoTime()
        return try {
            val models = listModels(profile)
            val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            ConnectionTestResult(
                ok = true,
                message = "Connected · ${models.size} model(s) available",
                latencyMs = latencyMs,
                modelCount = models.size,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ModelClientException) {
            ConnectionTestResult(
                ok = false,
                message = failure.message ?: "The connection could not be verified",
            )
        } catch (failure: Exception) {
            val mapped = NetworkErrorMapper.mapThrowable(failure, secretsOf(profile))
            ConnectionTestResult(
                ok = false,
                message = mapped.message ?: "The connection could not be verified",
            )
        }
    }

    /** Returns a derived client; [baseClient] is never mutated. */
    internal fun clientFor(profile: ApiProfile, streaming: Boolean): OkHttpClient {
        val timeoutSeconds = profile.timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS).toLong()
        return baseClient.newBuilder()
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(if (streaming) 0L else timeoutSeconds, TimeUnit.SECONDS)
            .apply { if (streaming) addInterceptor(ModelStreamIngressInterceptor) }
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun buildChatRequest(request: ChatRequest): Request {
        val url = GeminiUrl.streamUrl(
            request.profile.baseUrl,
            request.profile.allowInsecureHttp,
            request.modelId,
        )
        val payload = buildPayload(request)
        return try {
            val builder = Request.Builder()
                .url(url)
                .applyDefaultHeaders(request.profile, accept = "text/event-stream")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            OpenCodeSession
                .apply(builder, url, request.profile, request.conversationId)
                .build()
        } catch (failure: IllegalArgumentException) {
            throw ModelClientException(
                kind = ChatErrorKind.INVALID_REQUEST,
                detail = "The request headers are invalid",
                retryable = false,
            )
        }
    }

    private fun buildModelsRequest(profile: ApiProfile, pageToken: String?): Request {
        val url = GeminiUrl.modelsUrl(profile.baseUrl, profile.allowInsecureHttp, pageToken)
        return try {
            Request.Builder()
                .url(url)
                .applyDefaultHeaders(profile, accept = "application/json")
                .get()
                .build()
        } catch (failure: IllegalArgumentException) {
            throw ModelClientException(
                kind = ChatErrorKind.INVALID_REQUEST,
                detail = "The request headers are invalid",
                retryable = false,
            )
        }
    }

    private fun Request.Builder.applyDefaultHeaders(
        profile: ApiProfile,
        accept: String,
    ): Request.Builder {
        header("Content-Type", "application/json")
        header("Accept", accept)
        val apiKey = profile.apiKey?.trim().orEmpty()
        for ((rawName, rawValue) in profile.customHeaders) {
            val name = rawName.trim()
            if (name.isEmpty()) {
                throw ModelClientException(
                    kind = ChatErrorKind.INVALID_REQUEST,
                    detail = "Custom header name must not be blank",
                    retryable = false,
                )
            }
            if (name.equals("Content-Type", ignoreCase = true) ||
                name.equals("Accept", ignoreCase = true) ||
                name.equals("x-goog-api-key", ignoreCase = true)
            ) {
                continue
            }
            if (apiKey.isNotEmpty() && name.equals("Authorization", ignoreCase = true)) {
                continue
            }
            header(name, rawValue.trim())
        }
        if (apiKey.isNotEmpty()) {
            header("x-goog-api-key", apiKey)
        }
        return this
    }

    internal fun buildPayload(request: ChatRequest): String {
        val groups = ArrayList<GeminiContentGroup>()
        val systemParts = ArrayList<String>()
        val callNames = HashMap<String, String>()
        val providerCallIds = HashMap<String, String>()
        for (message in request.messages) {
            val role = message.role.trim().lowercase()
            if (role == "system") {
                if (message.content.isNotBlank()) {
                    systemParts += message.content
                }
                continue
            }
            if (role == "tool") {
                val name = message.toolName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: message.toolCallId?.let { callNames[it] }
                    ?: ""
                val part = buildJsonObject {
                    put(
                        "functionResponse",
                        buildJsonObject {
                            put("name", name)
                            message.toolCallId?.let { providerCallIds[it] }?.let { put("id", it) }
                            put("response", functionResponseObject(message.content))
                        },
                    )
                }
                val last = groups.lastOrNull()
                if (last != null && last.role == "user") {
                    last.parts += part
                } else {
                    groups += GeminiContentGroup("user", mutableListOf(part))
                }
                continue
            }
            if (message.content.isBlank() &&
                message.images.isEmpty() &&
                message.toolCalls.isEmpty()
            ) {
                continue
            }
            val geminiRole = if (role == "assistant" || role == "model") "model" else "user"
            val parts = ArrayList<JsonObject>()
            if (message.content.isNotBlank()) {
                parts += buildJsonObject { put("text", message.content) }
            }
            // System messages were handled above and stay text-only; only user
            // turns may carry inline image data.
            if (geminiRole == "user") {
                for (image in message.images) {
                    parts += buildJsonObject {
                        put(
                            "inlineData",
                            buildJsonObject {
                                put("mimeType", image.mimeType)
                                put("data", image.dataBase64)
                            },
                        )
                    }
                }
            }
            if (geminiRole == "model" && message.toolCalls.isNotEmpty()) {
                for (call in message.toolCalls) {
                    callNames[call.id] = call.name
                    call.providerCallId?.let { providerCallIds[call.id] = it }
                    parts += buildJsonObject {
                        put(
                            "functionCall",
                            buildJsonObject {
                                put("name", call.name)
                                call.providerCallId?.let { put("id", it) }
                                put("args", parseGeminiArguments(call.arguments))
                            },
                        )
                    }
                }
            }
            if (parts.isEmpty()) continue
            val last = groups.lastOrNull()
            if (last != null && last.role == geminiRole) {
                last.parts += parts
            } else {
                groups += GeminiContentGroup(geminiRole, parts)
            }
        }
        return buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    for (group in groups) {
                        add(
                            buildJsonObject {
                                put("role", group.role)
                                put(
                                    "parts",
                                    buildJsonArray {
                                        for (part in group.parts) {
                                            add(part)
                                        }
                                    },
                                )
                            },
                        )
                    }
                },
            )
            if (systemParts.isNotEmpty()) {
                put(
                    "systemInstruction",
                    buildJsonObject {
                        put(
                            "parts",
                            buildJsonArray {
                                for (part in systemParts) {
                                    add(buildJsonObject { put("text", part) })
                                }
                            },
                        )
                    },
                )
            }
            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put(
                                    "functionDeclarations",
                                    buildJsonArray {
                                        for (tool in request.tools) {
                                            add(
                                                buildJsonObject {
                                                    put("name", tool.name)
                                                    put("description", tool.description)
                                                    put("parameters", tool.parameters)
                                                }
                                            )
                                        }
                                    },
                                )
                            }
                        )
                    },
                )
                if (request.requireToolCall) {
                    put(
                        "toolConfig",
                        buildJsonObject {
                            put(
                                "functionCallingConfig",
                                buildJsonObject { put("mode", "ANY") },
                            )
                        },
                    )
                }
            }
            if (request.temperature != null || request.topP != null ||
                request.maxOutputTokens != null || request.thinkingLevel.requested
            ) {
                put(
                    "generationConfig",
                    buildJsonObject {
                        request.temperature?.let { temperature ->
                            if (!temperature.isFinite()) {
                                throw ModelClientException(
                                    kind = ChatErrorKind.INVALID_REQUEST,
                                    detail = "Temperature must be a finite number",
                                    retryable = false,
                                )
                            }
                            if (temperature != 1.0) put("temperature", temperature)
                        }
                        request.maxOutputTokens?.let { maxTokens ->
                            put("maxOutputTokens", maxTokens)
                        }
                        request.topP?.let { topP ->
                            if (!topP.isFinite() || topP < 0.0 || topP > 1.0) {
                                throw ModelClientException(
                                    kind = ChatErrorKind.INVALID_REQUEST,
                                    detail = "top_p must be between 0 and 1",
                                    retryable = false,
                                )
                            }
                            put("topP", topP)
                        }
                        request.thinkingLevel.takeIf { it.requested }?.let { level ->
                            put(
                                "thinkingConfig",
                                buildJsonObject {
                                    // Gemini 2.5 uses a token budget; newer models accept
                                    // the effort-style thinkingLevel field instead.
                                    if (request.modelId.lowercase().contains("gemini-2.5")) {
                                        level.geminiBudget?.let { put("thinkingBudget", it) }
                                    } else {
                                        level.geminiLevel?.let { put("thinkingLevel", it) }
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }.toString()
    }

    private fun parseModelsPage(
        response: Response,
        secrets: List<String>,
    ): GeminiModelsPage {
        if (!response.isSuccessful) {
            throw NetworkErrorMapper.mapHttp(response.code, readErrorBody(response), secrets)
        }
        val body = try {
            response.body.readBoundedModelJson()
        } catch (failure: IOException) {
            throw ModelClientException(
                kind = ChatErrorKind.UNKNOWN,
                detail = "The server returned no model list",
                retryable = false,
            )
        }
        val root = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: throw ModelClientException(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned no model list",
            retryable = false,
        )
        geminiErrorEvent(root, secrets)?.let { error ->
            throw ModelClientException(
                kind = error.kind,
                httpCode = error.httpCode,
                detail = error.detail,
                retryable = error.retryable,
            )
        }
        val models = root["models"] as? JsonArray ?: throw ModelClientException(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned no model list",
            retryable = false,
        )
        val parsed = ArrayList<RemoteModel>()
        for (element in models) {
            val item = element as? JsonObject ?: continue
            val name = item.jsonStringOrNull("name")?.trim().orEmpty()
            if (name.isEmpty()) continue
            val id = name.removePrefix("models/").trim()
            if (id.isEmpty()) continue
            val methods = item["supportedGenerationMethods"] as? JsonArray
            if (methods != null) {
                val supportsGenerateContent = methods.any { method ->
                    (method as? JsonPrimitive)?.contentOrNull == "generateContent"
                }
                if (!supportsGenerateContent) continue
            }
            val displayName = item
                .jsonStringOrNull("displayName")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val inputLimit = item.positiveIntField("inputTokenLimit")
            val totalWindow = item.positiveIntField("contextWindow")
            parsed += RemoteModel(
                id = id,
                displayName = displayName,
                // Preserve the old numeric display value but record an explicit
                // input-only declaration independently of the legacy total alias.
                contextWindow = inputLimit ?: totalWindow,
                maxOutputTokens = item.positiveIntField("outputTokenLimit", "maxOutputTokens"),
                capabilitiesJson = inputLimit?.let {
                    ModelCapabilities(
                        providerInputTokenLimit = it,
                        providerTotalContextTokenLimit = totalWindow,
                    ).toJson()
                },
            )
        }
        val nextPageToken = root
            .jsonStringOrNull("nextPageToken")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return GeminiModelsPage(parsed, nextPageToken)
    }

    private fun unparseableStreamError(): ChatEvent.Error = ChatEvent.Error(
        kind = ChatErrorKind.UNKNOWN,
        detail = "The stream could not be parsed",
        retryable = false,
    )

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_MODEL_PAGES = 10
        const val MAX_TIMEOUT_SECONDS = 86_400
    }
}

private class GeminiContentGroup(
    val role: String,
    val parts: MutableList<JsonObject>,
)

private fun functionResponseObject(content: String): JsonObject {
    val trimmed = content.trim()
    if (trimmed.isNotEmpty()) {
        try {
            val parsed = Json.parseToJsonElement(trimmed)
            if (parsed is JsonObject) return parsed
        } catch (failure: Exception) {
            // Fall through to the plain-text wrapper.
        }
    }
    return buildJsonObject { put("content", content) }
}

private fun parseGeminiArguments(raw: String): JsonObject {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return JsonObject(emptyMap())
    return try {
        Json.parseToJsonElement(trimmed) as? JsonObject ?: JsonObject(emptyMap())
    } catch (failure: Exception) {
        JsonObject(emptyMap())
    }
}

private data class GeminiModelsPage(
    val models: List<RemoteModel>,
    val nextPageToken: String?,
)

private fun ModelClientException.toChatError(): ChatEvent.Error = ChatEvent.Error(
    kind = kind,
    httpCode = httpCode,
    detail = detail,
    retryable = retryable,
)

private fun Throwable.toStartErrorEvent(secrets: List<String>): ChatEvent.Error {
    if (this is ModelClientException) {
        return ChatEvent.Error(
            kind = kind,
            httpCode = httpCode,
            detail = detail,
            retryable = retryable,
        )
    }
    val mapped = NetworkErrorMapper.mapThrowable(this, secrets)
    return ChatEvent.Error(
        kind = mapped.kind,
        httpCode = mapped.httpCode,
        detail = mapped.detail,
        retryable = mapped.retryable,
    )
}

private fun readErrorBody(response: Response): String = try {
    response.peekBody(NetworkErrorMapper.MAX_ERROR_BODY_BYTES).use { body -> body.string() }
} catch (failure: IOException) {
    ""
}

/**
 * Turns a successful but non-SSE response body into a sanitized error. SSE requests do not
 * normally produce this path, so a valid non-streaming payload is surfaced as a protocol
 * mismatch rather than silently accepted as a single stream frame.
 */
private fun mapNonSseResponse(
    response: Response,
    decoder: GeminiStreamDecoder,
    secrets: List<String>,
): ChatEvent.Error {
    val body = try {
        response.body.readBoundedModelJson()
    } catch (failure: IOException) {
        ""
    }
    val events = try {
        when (val step = decoder.handle(body)) {
            is GeminiStreamStep.Done -> step.events
            is GeminiStreamStep.Emit, GeminiStreamStep.Ignore -> {
                // The complete non-SSE body is being classified, not consumed as an SSE
                // stream. Preserve the protocol-mismatch classification for valid JSON.
                val frameEvents = (step as? GeminiStreamStep.Emit)?.events.orEmpty()
                frameEvents + (decoder.handle("[DONE]") as? GeminiStreamStep.Done)?.events.orEmpty()
            }
        }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        emptyList()
    }
    val error = events.firstOrNull { it is ChatEvent.Error } as? ChatEvent.Error
    if (error != null) return error
    if (events.any { it is ChatEvent.Finish } || body.contains("candidates")) {
        return ChatEvent.Error(
            kind = ChatErrorKind.SERVER,
            detail = "The server returned an unexpected response",
            retryable = false,
        )
    }
    val mapped = NetworkErrorMapper.mapThrowable(
        IOException("The server returned an unexpected response"),
        secrets,
    )
    return ChatEvent.Error(
        kind = mapped.kind,
        httpCode = mapped.httpCode,
        detail = mapped.detail,
        retryable = mapped.retryable,
    )
}

/**
 * Normalizes Gemini base URLs and builds key-free endpoints.
 *
 * Accepted forms include the bare host, a base with `/v1beta`, `/v1` or `/v1alpha`,
 * trailing slashes, `/models`, and pasted model endpoints such as
 * `/v1beta/models/gemini-2.0-flash:generateContent`. A custom proxy prefix before the
 * version segment is preserved. Any query or fragment on the configured base URL is
 * dropped so credentials can never survive in a query string.
 */
internal object GeminiUrl {
    const val DEFAULT_VERSION = "v1beta"
    const val MODELS_PAGE_SIZE = 1000
    private val VERSIONS = setOf("v1beta", "v1", "v1alpha")

    fun normalizeBase(baseUrl: String, allowInsecureHttp: Boolean): HttpUrl {
        val parsed = EndpointUrl.parseBaseUrl(baseUrl, allowInsecureHttp)
        val segments = parsed.pathSegments.filter { it.isNotEmpty() }.toMutableList()

        val last = segments.lastOrNull()
        if (last != null &&
            (last.endsWith(":generateContent") || last.endsWith(":streamGenerateContent"))
        ) {
            segments.removeAt(segments.lastIndex)
            if (segments.lastOrNull() == "models") {
                segments.removeAt(segments.lastIndex)
            }
        } else if (segments.size >= 3 &&
            segments.lastOrNull() == "models" &&
            segments.getOrNull(segments.lastIndex - 1)?.let { it in VERSIONS } == true
        ) {
            segments.removeAt(segments.lastIndex)
        } else if (segments.size >= 3 &&
            segments.getOrNull(segments.lastIndex - 1) == "models" &&
            segments.getOrNull(segments.lastIndex - 2)?.let { it in VERSIONS } == true
        ) {
            // A pasted `/v1beta/models/{modelId}` resource (without a method suffix).
            segments.removeAt(segments.lastIndex)
            if (segments.lastOrNull() == "models") {
                segments.removeAt(segments.lastIndex)
            }
        }

        while (segments.lastOrNull() == "models") {
            segments.removeAt(segments.lastIndex)
        }
        val version = segments.lastOrNull()
        if (version == null || version !in VERSIONS) {
            segments += DEFAULT_VERSION
        }

        val builder = HttpUrl.Builder()
            .scheme(parsed.scheme)
            .host(parsed.host)
            .port(parsed.port)
        for (segment in segments) {
            builder.addPathSegment(segment)
        }
        return builder.query(null).fragment(null).build()
    }

    fun streamUrl(baseUrl: String, allowInsecureHttp: Boolean, modelId: String): HttpUrl {
        val normalizedModelId = normalizeModelId(modelId)
        if (normalizedModelId.isEmpty()) {
            throw ModelClientException(
                kind = ChatErrorKind.INVALID_REQUEST,
                detail = "Model ID must not be empty",
                retryable = false,
            )
        }
        return normalizeBase(baseUrl, allowInsecureHttp).newBuilder()
            .addPathSegment("models")
            .addPathSegment("$normalizedModelId:streamGenerateContent")
            .addQueryParameter("alt", "sse")
            .build()
    }

    fun modelsUrl(baseUrl: String, allowInsecureHttp: Boolean, pageToken: String?): HttpUrl {
        val builder = normalizeBase(baseUrl, allowInsecureHttp).newBuilder()
            .addPathSegment("models")
            .addQueryParameter("pageSize", MODELS_PAGE_SIZE.toString())
        if (!pageToken.isNullOrEmpty()) {
            builder.addQueryParameter("pageToken", pageToken)
        }
        return builder.build()
    }

    fun normalizeModelId(modelId: String): String {
        val trimmed = modelId.trim()
        return if (trimmed.startsWith("models/")) {
            trimmed.removePrefix("models/").trim()
        } else {
            trimmed
        }
    }
}

internal sealed interface GeminiStreamStep {
    data class Emit(val events: List<ChatEvent>) : GeminiStreamStep
    data class Done(val events: List<ChatEvent>) : GeminiStreamStep
    data object Ignore : GeminiStreamStep
}

/**
 * Stateful decoder for Gemini GenerateContent SSE payloads. It collects delta parts and
 * the latest usage metadata, emitting usage and finish only once per stream. Malformed
 * frames are ignored; EOF without a completion signal ends in an error. A stream that
 * delivered partial data preserves it. Terminal frames never emit a second Finish.
 */
internal class GeminiStreamDecoder(
    private val secrets: List<String>,
    private val priorCallIds: Set<String> = emptySet(),
    private val strictTools: Boolean = false,
) {
    private var toolEnvelopeValid = true
    private var pendingUsage: TokenUsage? = null
    private var sawValidData = false
    private var finishReason: String? = null
    private var terminal = false
    var responseId: String? = null
        private set
    private val pendingToolCalls = ArrayList<WireToolCall>()
    private var nextToolCallIndex = 0
    private var toolCallsEmitted = false

    fun handle(data: String): GeminiStreamStep {
        if (terminal) return GeminiStreamStep.Ignore
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return GeminiStreamStep.Ignore
        if (trimmed == "[DONE]") {
            terminal = true
            return GeminiStreamStep.Done(eofEventsLocked(completed = true))
        }
        // A JsonObject alone would collapse duplicate keys, possibly
        // turning malformed args into a valid-looking tool request.
        // Remember earlier malformed frames too; ordinary text without any
        // tool exchange still follows the original decoder.
        if (strictTools && !validToolEnvelope(trimmed)) toolEnvelopeValid = false
        if (!toolEnvelopeValid && pendingToolCalls.isNotEmpty()) {
            terminal = true
            pendingToolCalls.clear()
            return GeminiStreamStep.Done(listOf(malformedToolEnvelope()))
        }
        val root = try {
            Json.parseToJsonElement(trimmed) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return GeminiStreamStep.Ignore
        captureResponseId(root)

        geminiErrorEvent(root, secrets)?.let { error ->
            terminal = true
            return GeminiStreamStep.Done(listOf(error))
        }

        val candidates = root["candidates"] as? JsonArray
        val promptFeedback = root["promptFeedback"] as? JsonObject
        val blockReason = promptFeedback?.jsonStringOrNull("blockReason")?.trim()
        if (!blockReason.isNullOrEmpty() && candidates.isNullOrEmpty()) {
            terminal = true
            val blockMessage = promptFeedback?.jsonStringOrNull("blockReasonMessage")?.trim()
            val raw = buildString {
                append("The prompt was blocked: ").append(blockReason)
                if (!blockMessage.isNullOrEmpty()) {
                    append(" (").append(blockMessage).append(')')
                }
            }
            val detail = NetworkErrorMapper.sanitizeDetail(raw, secrets)
                ?: "The prompt was blocked"
            return GeminiStreamStep.Done(
                listOf(
                    ChatEvent.Error(
                        kind = ChatErrorKind.INVALID_REQUEST,
                        detail = detail,
                        retryable = false,
                    ),
                ),
            )
        }

        val events = ArrayList<ChatEvent>(4)
        val candidate = selectCandidate(candidates)
        var sawFinish = false
        if (candidate != null) {
            val content = candidate["content"] as? JsonObject
            val parts = content?.get("parts") as? JsonArray
            if (parts != null) {
                for (element in parts) {
                    val part = element as? JsonObject ?: continue
                    if ("functionCall" in part && part["functionCall"] !is JsonNull) {
                        val functionCall = part["functionCall"] as? JsonObject
                        val name = functionCall?.jsonStringOrNull("name")?.trim().orEmpty()
                        if (!toolEnvelopeValid || functionCall == null || name.isEmpty()) {
                            terminal = true
                            pendingToolCalls.clear()
                            return GeminiStreamStep.Done(listOf(malformedToolEnvelope()))
                        }
                        val index = nextToolCallIndex++
                        val providerId = functionCall.jsonStringOrNull("id")
                            ?.takeIf { it.isNotBlank() }
                        val args = functionCall["args"] as? JsonObject
                        pendingToolCalls += WireToolCall(
                            id = providerId ?: "call_$index",
                            name = name,
                            arguments = args?.toString() ?: "{}",
                            providerCallId = providerId,
                        )
                        continue
                    }
                    val text = part.jsonStringOrNull("text") ?: continue
                    if (text.isEmpty()) continue
                    val thought = (part["thought"] as? JsonPrimitive)?.contentOrNull == "true"
                    events += if (thought) {
                        ChatEvent.ReasoningDelta(text)
                    } else {
                        ChatEvent.TextDelta(text)
                    }
                }
            }
            val reason = candidate.jsonStringOrNull("finishReason")?.trim()
            if (!reason.isNullOrEmpty() && reason != "FINISH_REASON_UNSPECIFIED") {
                finishReason = reason
                sawFinish = true
            }
        }

        val usage = geminiUsageFrom(root)
        if (usage != null) {
            pendingUsage = usage
        }

        if (sawFinish) {
            terminal = true
            emitPendingToolCalls(events)
            pendingUsage?.let { events += ChatEvent.UsageUpdated(it) }
            events += ChatEvent.Finish(mapGeminiFinishReason(finishReason))
            return GeminiStreamStep.Done(events)
        }

        if (events.isNotEmpty() || usage != null || pendingToolCalls.isNotEmpty()) {
            sawValidData = true
        }
        return if (events.isEmpty()) GeminiStreamStep.Ignore else GeminiStreamStep.Emit(events)
    }

    private fun captureResponseId(root: JsonObject) {
        if (responseId != null) return
        responseId = (root.jsonStringOrNull("responseId")
            ?: root.jsonStringOrNull("response_id"))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun eofEvents(): List<ChatEvent> {
        if (terminal) return emptyList()
        terminal = true
        return eofEventsLocked(completed = false)
    }

    private fun eofEventsLocked(completed: Boolean): List<ChatEvent> =
        if (sawValidData) {
            val events = ArrayList<ChatEvent>(3)
            if (completed) {
                emitPendingToolCalls(events)
            } else {
                pendingToolCalls.clear()
            }
            pendingUsage?.let { events += ChatEvent.UsageUpdated(it) }
            events += if (completed) {
                ChatEvent.Finish(null)
            } else {
                ChatEvent.Error(
                    kind = ChatErrorKind.NETWORK,
                    detail = "The response stream ended before completion",
                    retryable = true,
                    interrupted = true,
                )
            }
            events
        } else {
            listOf(
                ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The server returned an empty or unreadable response",
                    retryable = false,
                ),
            )
        }

    private fun emitPendingToolCalls(events: MutableList<ChatEvent>) {
        if (toolCallsEmitted || pendingToolCalls.isEmpty()) return
        toolCallsEmitted = true
        // Gemini may omit the ID. Assign a local pairing ID that does not
        // collide with a previous round or any explicit ID in this batch.
        // An explicit duplicate remains duplicate so authorization can reject it.
        val occupied = priorCallIds.toMutableSet()
        pendingToolCalls.mapNotNullTo(occupied) { it.providerCallId }
        var nextSynthetic = nextToolCallIndex
        val calls = pendingToolCalls.map { call ->
            if (call.providerCallId != null) call else {
                var id = call.id
                while (!occupied.add(id)) id = "call_${nextSynthetic++}"
                call.copy(id = id)
            }
        }
        events += ChatEvent.ToolCall(calls)
    }
}

private fun selectCandidate(candidates: JsonArray?): JsonObject? {
    if (candidates == null) return null
    val objects = candidates.mapNotNull { it as? JsonObject }
    return objects.firstOrNull { candidate ->
        val index = (candidate["index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        index == 0
    } ?: objects.firstOrNull()
}

internal fun mapGeminiFinishReason(raw: String?): String? {
    val reason = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (reason) {
        "STOP" -> "stop"
        "MAX_TOKENS" -> "length"
        "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> "content_filter"
        "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL" -> "tool_use"
        else -> reason
    }
}

internal fun geminiUsageFrom(root: JsonObject): TokenUsage? {
    val metadata = root["usageMetadata"] as? JsonObject ?: return null
    val prompt = intOrNull(metadata["promptTokenCount"])
    val completion = intOrNull(metadata["candidatesTokenCount"])
    val thought = intOrNull(metadata["thoughtsTokenCount"])
    val cached = intOrNull(metadata["cachedContentTokenCount"])
    if (prompt == null && completion == null && thought == null && cached == null) return null
    val total = intOrNull(metadata["totalTokenCount"])
        ?: ((prompt ?: 0) + (completion ?: 0) + (thought ?: 0))
    return TokenUsage(
        promptTokens = prompt,
        completionTokens = completion,
        totalTokens = total,
        reasoningTokens = thought,
        cachedTokens = cached,
    )
}

private fun intOrNull(element: kotlinx.serialization.json.JsonElement?): Int? =
    (element as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

/**
 * Maps an error payload embedded in an SSE stream to a sanitized [ChatEvent.Error].
 * Numeric `code` (or a canonical Google status when no numeric code is present) is routed
 * through [NetworkErrorMapper.mapHttp]; the stream error kind disambiguates cases such as
 * HTTP 400 carrying an invalid API key. No message is emitted without redaction.
 */
internal fun geminiErrorEvent(
    root: JsonObject,
    secrets: List<String>,
): ChatEvent.Error? {
    val errorElement = root["error"] ?: return null
    if (errorElement is JsonNull) return null
    val errorObject = errorElement as? JsonObject
    val numericCode = (errorObject?.get("code") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    val status = errorObject?.jsonStringOrNull("status")?.trim()?.takeIf { it.isNotEmpty() }
    val httpCode = numericCode?.takeIf { it in 100..599 }
        ?: geminiHttpStatusFromStatus(status)
    if (httpCode == null) {
        return NetworkErrorMapper.streamErrorFrom(root, secrets) ?: ChatEvent.Error(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned an error",
            retryable = false,
        )
    }
    val mapped = NetworkErrorMapper.mapHttp(httpCode, root.toString(), secrets)
    val streamKind = NetworkErrorMapper.streamErrorFrom(root, secrets)?.kind
    val kind = if (streamKind != null && streamKind != ChatErrorKind.UNKNOWN) {
        streamKind
    } else {
        mapped.kind
    }
    val retryable = kind == ChatErrorKind.RATE_LIMIT ||
        kind == ChatErrorKind.SERVER ||
        kind == ChatErrorKind.TIMEOUT
    return ChatEvent.Error(
        kind = kind,
        detail = mapped.detail,
        httpCode = mapped.httpCode,
        retryable = retryable,
    )
}

private fun geminiHttpStatusFromStatus(status: String?): Int? = when (status?.uppercase()) {
    "INVALID_ARGUMENT", "FAILED_PRECONDITION", "OUT_OF_RANGE" -> 400
    "UNAUTHENTICATED", "API_KEY_INVALID" -> 401
    "PERMISSION_DENIED" -> 403
    "NOT_FOUND" -> 404
    "ALREADY_EXISTS", "ABORTED" -> 409
    "RESOURCE_EXHAUSTED" -> 429
    "CANCELLED" -> 499
    "INTERNAL", "DATA_LOSS", "UNKNOWN" -> 500
    "UNIMPLEMENTED" -> 501
    "UNAVAILABLE" -> 503
    "DEADLINE_EXCEEDED" -> 504
    else -> null
}

private fun secretsOf(profile: ApiProfile): List<String> {
    val secrets = ArrayList<String>(6)
    profile.apiKey?.let { key ->
        if (key.isNotBlank()) {
            addSecret(key, secrets)
            addSecret(key.trim(), secrets)
        }
    }
    for ((rawName, rawValue) in profile.customHeaders) {
        val name = rawName.trim()
        when {
            name.equals("x-goog-api-key", ignoreCase = true) -> addSecret(rawValue, secrets)
            name.equals("Authorization", ignoreCase = true) -> {
                addSecret(rawValue, secrets)
                val value = rawValue.trim()
                val separator = value.indexOfFirst { it.isWhitespace() }
                if (separator >= 0) {
                    addSecret(value.substring(separator + 1), secrets)
                }
            }
        }
    }
    return secrets
}

private fun addSecret(raw: String, secrets: MutableList<String>) {
    val value = raw.trim()
    if (value.length >= 2 && value !in secrets) {
        secrets += value
    }
    if (raw != value && raw.length >= 2 && raw !in secrets) {
        secrets += raw
    }
}

private suspend fun <T> Call.awaitResponse(
    secrets: List<String>,
    handler: (Response) -> T,
): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation {
        try {
            cancel()
        } catch (_: IllegalStateException) {
            // The call already completed.
        }
    }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                continuation.resumeWith(
                    Result.failure(NetworkErrorMapper.mapThrowable(e, secrets)),
                )
            }

            override fun onResponse(call: Call, response: Response) {
                if (!continuation.isActive) {
                    response.close()
                    return
                }
                val result = runCatching { response.use { handler(it) } }
                continuation.resumeWith(result)
            }
        },
    )
}
