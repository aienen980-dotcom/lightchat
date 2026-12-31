package com.lightchat.app.network.anthropic

import com.lightchat.app.network.readBoundedModelJson
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS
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
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.network.jsonStringOrNull
import com.lightchat.app.network.positiveIntField
import com.lightchat.app.network.withRequestTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Client for the Anthropic Messages protocol.
 *
 * The protocol differs from the OpenAI-compatible clients in a few places:
 *  - authentication uses `x-api-key` plus the required `anthropic-version` header;
 *  - requests cannot reuse OpenAI fields such as `max_completion_tokens` or `system`;
 *  - the SSE stream is a named-event protocol (`message_start`, `content_block_delta`,
 *    `message_delta`, `message_stop`, ...) with usage split across frames.
 *
 * The client is internal because callers go through [com.lightchat.app.network.ModelClient],
 * which owns protocol selection and profile-based configuration.
 */
internal class AnthropicMessagesClient(
    private val baseClient: OkHttpClient,
) {
    fun streamChat(request: ChatRequest): Flow<ChatEvent> = callbackFlow {
        val delivery = ModelStreamDelivery(this)
        val profile = request.profile
        val secrets = secretsOf(profile)
        val strictTools = request.hasGuardedToolsOnWire()
        val decoder = AnthropicStreamDecoder(secrets, strictTools)

        var closed = false
        var eventSource: EventSource? = null

        fun finishAll(events: List<ChatEvent>) {
            if (closed) return
            closed = true
            for (event in events) {
                if (!delivery.send(event)) break
            }
            close()
        }

        val attempt = request.requestTrace?.forAttempt()
        val httpRequest = try {
            buildChatRequest(request).also { attempt?.noteSerialized() }
        } catch (failure: Exception) {
            finishAll(listOf(failure.toStartErrorEvent(secrets)))
            awaitClose { }
            return@callbackFlow
        }

        val client = try {
            clientFor(profile, streaming = true).withRequestTrace(attempt)
        } catch (failure: Exception) {
            finishAll(listOf(failure.toStartErrorEvent(secrets)))
            awaitClose { }
            return@callbackFlow
        }

        val firstChunkSent = java.util.concurrent.atomic.AtomicBoolean(false)
        var responseIdNoted = false
        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                attempt?.noteResponse(response)
            }

            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String,
            ) {
                if (closed) return
                if (data.isNotEmpty()) attempt?.noteData()
                if (request.trackTimings && data.isNotEmpty() &&
                    firstChunkSent.compareAndSet(false, true)
                ) {
                    if (!delivery.send(ChatEvent.FirstChunk)) return
                }
                val step = try {
                    decoder.handle(type, data)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    finishAll(
                        listOf(
                            ChatEvent.Error(
                                kind = ChatErrorKind.UNKNOWN,
                                detail = "The stream could not be parsed",
                                retryable = false,
                            )
                        )
                    )
                    return
                }
                if (!responseIdNoted) {
                    decoder.responseId?.let { captured ->
                        responseIdNoted = true
                        attempt?.noteResponseId(captured)
                    }
                }
                when (step) {
                    is AnthropicStreamStep.Emit -> {
                        for (event in step.events) {
                            if (closed) return
                            attempt?.noteEvent(event)
                            if (!delivery.send(event)) return
                        }
                    }
                    is AnthropicStreamStep.Done -> { step.events.forEach { attempt?.noteEvent(it) }; finishAll(step.events) }
                    AnthropicStreamStep.Ignore -> Unit
                }
            }

            override fun onClosed(eventSource: EventSource) {
                if (closed) return
                finishAll(decoder.eofEvents())
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                if (closed) return
                if (isModelStreamFrameLimitFailure(t)) {
                    closeModelStreamFailureResponse(response)
                    finishAll(listOf(modelStreamFrameLimitError()))
                    return
                }
                finishAll(mapSseFailure(t, response, secrets, strictTools))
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
        } catch (cancellation: CancellationException) {
            throw cancellation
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
        val seenCursors = HashSet<String>()
        var afterId: String? = null
        var pageCount = 0
        while (pageCount < MAX_MODEL_PAGES) {
            val request = buildModelsRequest(profile, afterId)
            val page = client.newCall(request).awaitResponse(secrets) { response ->
                parseModelsPage(response, secrets)
            }
            pageCount++
            for (model in page.models) {
                if (seenIds.add(model.id)) {
                    models += model
                }
            }
            if (!page.hasMore) break
            val next = page.lastId?.trim()?.takeIf { it.isNotEmpty() }
            if (next == null) break
            if (!seenCursors.add(next)) break
            afterId = next
        }
        return models
    }

    suspend fun testConnection(profile: ApiProfile): ConnectionTestResult {
        val startedAt = System.nanoTime()
        return try {
            val models = listModels(profile)
            val latencyMs = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
            ConnectionTestResult(
                ok = true,
                message = "Connected · ${models.size} model(s) available",
                latencyMs = latencyMs,
                modelCount = models.size,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ModelClientException) {
            ConnectionTestResult(
                ok = false,
                message = failure.message ?: "Connection failed",
            )
        } catch (failure: Exception) {
            val mapped = NetworkErrorMapper.mapThrowable(failure, secretsOf(profile))
            ConnectionTestResult(
                ok = false,
                message = mapped.message ?: "Connection failed",
            )
        }
    }

    private fun buildChatRequest(request: ChatRequest): Request {
        val profile = request.profile
        val payload = buildPayload(request)
        val resolvedUrl = resolveUrl(
            baseUrl = profile.baseUrl,
            allowInsecureHttp = profile.allowInsecureHttp,
            endpointPath = EndpointUrl.MESSAGES_PATH,
        )
        return try {
            Request.Builder()
                .url(resolvedUrl)
                .applyDefaultHeaders(profile, accept = "text/event-stream")
                .apply { OpenCodeSession.apply(this, resolvedUrl, profile, request.conversationId) }
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (failure: IllegalArgumentException) {
            throw ModelClientException(
                kind = ChatErrorKind.INVALID_REQUEST,
                detail = "The request headers are invalid",
                retryable = false,
                cause = failure,
            )
        }
    }

    private fun buildModelsRequest(profile: ApiProfile, afterId: String?): Request {
        val baseUrl = resolveUrl(
            baseUrl = profile.baseUrl,
            allowInsecureHttp = profile.allowInsecureHttp,
            endpointPath = EndpointUrl.MODELS_PATH,
        )
        val urlBuilder = baseUrl.newBuilder()
            .addQueryParameter("limit", MODEL_PAGE_LIMIT)
        if (afterId != null) {
            urlBuilder.addQueryParameter("after_id", afterId)
        }
        val url = urlBuilder.build()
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
                cause = failure,
            )
        }
    }

    internal fun buildPayload(request: ChatRequest): String {
        val systems = ArrayList<String>()
        val messages = ArrayList<AnthropicPayloadMessage>()
        for (wire in request.messages) {
            val role = wire.role.trim().lowercase()
            when (role) {
                "system" -> {
                    if (wire.content.isNotBlank()) systems += wire.content
                }
                "assistant" -> messages += AnthropicPayloadMessage("assistant", wire = wire)
                "user" -> messages += AnthropicPayloadMessage("user", wire = wire)
                "tool" -> {
                    val last = messages.lastOrNull()
                    if (last != null && last.toolResults.isNotEmpty()) {
                        messages[messages.lastIndex] =
                            last.copy(toolResults = last.toolResults + wire)
                    } else {
                        messages += AnthropicPayloadMessage(
                            role = "user",
                            toolResults = listOf(wire),
                        )
                    }
                }
                else -> Unit
            }
        }
        val system = systems.joinToString("\n\n").takeIf { it.isNotEmpty() }
        val temperature = request.temperature
        if (temperature != null && !temperature.isFinite()) {
            throw ModelClientException(
                kind = ChatErrorKind.INVALID_REQUEST,
                detail = "Temperature must be a finite number",
                retryable = false,
            )
        }
        return buildJsonObject {
            put("model", request.modelId)
            put("max_tokens", request.maxOutputTokens ?: ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS)
            put("stream", true)
            if (!system.isNullOrEmpty()) {
                put("system", system)
            }
            put(
                "messages",
                buildJsonArray {
                    for (message in messages) {
                        add(
                            buildJsonObject {
                                put("role", message.role)
                                if (message.toolResults.isNotEmpty()) {
                                    put("content", buildToolResultBlocks(message.toolResults))
                                } else {
                                    put(
                                        "content",
                                        buildMessageContent(message.role, message.wire!!),
                                    )
                                }
                            }
                        )
                    }
                }
            )
            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in request.tools) {
                            add(
                                buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("input_schema", tool.parameters)
                                }
                            )
                        }
                    },
                )
                if (request.requireToolCall) {
                    put(
                        "tool_choice",
                        buildJsonObject { put("type", "any") },
                    )
                }
            }
            if (temperature != null && temperature != 1.0) {
                put("temperature", temperature)
            }
            request.topP?.let { topP ->
                if (!topP.isFinite() || topP < 0.0 || topP > 1.0) {
                    throw ModelClientException(
                        kind = ChatErrorKind.INVALID_REQUEST,
                        detail = "top_p must be between 0 and 1",
                        retryable = false,
                    )
                }
                put("top_p", topP)
            }
            request.thinkingLevel.anthropicValue?.let { effort ->
                put("output_config", buildJsonObject { put("effort", effort) })
            }
        }.toString()
    }

    private fun buildToolResultBlocks(results: List<WireMessage>): JsonArray =
        buildJsonArray {
            for (result in results) {
                add(
                    buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", result.toolCallId.orEmpty())
                        put("content", result.content)
                    }
                )
            }
        }

    private fun buildMessageContent(role: String, wire: WireMessage): JsonElement {
        if (role == "assistant" && wire.toolCalls.isNotEmpty()) {
            return buildJsonArray {
                if (wire.content.isNotBlank()) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", wire.content)
                        }
                    )
                }
                for (call in wire.toolCalls) {
                    add(
                        buildJsonObject {
                            put("type", "tool_use")
                            put("id", call.id)
                            put("name", call.name)
                            put("input", parseAnthropicArguments(call.arguments))
                        }
                    )
                }
            }
        }
        if (role == "user" && wire.images.isNotEmpty()) {
            return buildJsonArray {
                if (wire.content.isNotBlank()) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", wire.content)
                        }
                    )
                }
                for (image in wire.images) {
                    add(
                        buildJsonObject {
                            put("type", "image")
                            put(
                                "source",
                                buildJsonObject {
                                    put("type", "base64")
                                    put("media_type", image.mimeType)
                                    put("data", image.dataBase64)
                                },
                            )
                        }
                    )
                }
            }
        }
        return JsonPrimitive(wire.content)
    }

    /**
     * Sets the headers every Anthropic request carries, then applies user-supplied headers
     * without letting them override authentication or protocol-required fields.
     */
    private fun Request.Builder.applyDefaultHeaders(profile: ApiProfile, accept: String): Request.Builder {
        val apiKey = profile.apiKey?.trim().orEmpty()
        val hasApiKey = apiKey.isNotEmpty()
        header("Content-Type", "application/json")
        header("Accept", accept)
        header(ANTHROPIC_VERSION_HEADER, ANTHROPIC_VERSION)
        for ((rawName, rawValue) in profile.customHeaders) {
            val name = rawName.trim()
            if (name.isEmpty()) {
                throw ModelClientException(
                    kind = ChatErrorKind.INVALID_REQUEST,
                    detail = "Custom header name must not be blank",
                    retryable = false,
                )
            }
            if (isProtectedHeader(name, hasApiKey)) {
                // Auth and protocol headers are owned by this client and can never be
                // overridden by profile custom headers.
                continue
            }
            header(name, rawValue.trim())
        }
        if (hasApiKey) {
            header("x-api-key", apiKey)
        }
        return this
    }

    private fun isProtectedHeader(name: String, hasApiKey: Boolean): Boolean = when {
        name.equals("Content-Type", ignoreCase = true) -> true
        name.equals("Accept", ignoreCase = true) -> true
        name.equals(ANTHROPIC_VERSION_HEADER, ignoreCase = true) -> true
        hasApiKey && name.equals("x-api-key", ignoreCase = true) -> true
        hasApiKey && name.equals("Authorization", ignoreCase = true) -> true
        else -> false
    }

    /**
     * Resolves an Anthropic endpoint path against a user-supplied base URL without ever
     * duplicating `/v1` or an already-pasted endpoint suffix. Custom proxy path prefixes are
     * preserved. The query, fragment, and userinfo are dropped or rejected by EndpointUrl.
     */
    private fun resolveUrl(baseUrl: String, allowInsecureHttp: Boolean, endpointPath: String): HttpUrl {
        val base = EndpointUrl.parseBaseUrl(baseUrl, allowInsecureHttp)
        var basePath = base.encodedPath.trimEnd('/')
        for (suffix in listOf(
            EndpointUrl.MESSAGES_PATH,
            EndpointUrl.MODELS_PATH,
            EndpointUrl.CHAT_COMPLETIONS_PATH,
            EndpointUrl.RESPONSES_PATH,
        )) {
            if (basePath.endsWith(suffix)) {
                basePath = basePath.removeSuffix(suffix)
                break
            }
        }
        basePath = basePath.trimEnd('/')
        if (!basePath.endsWith("/v1")) {
            basePath += "/v1"
        }
        val endpoint = if (endpointPath.startsWith('/')) endpointPath else "/$endpointPath"
        return base.newBuilder()
            .encodedPath(basePath + endpoint)
            .query(null)
            .fragment(null)
            .build()
    }

    private fun parseModelsPage(response: Response, secrets: List<String>): ModelsPage {
        if (!response.isSuccessful) {
            throw NetworkErrorMapper.mapHttp(response.code, readErrorBody(response), secrets)
        }
        val root = try {
            Json.parseToJsonElement(response.body.readBoundedModelJson().trim()) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: throw ModelClientException(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned an unreadable model list",
            retryable = false,
        )
        NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { error ->
            throw ModelClientException(
                kind = error.kind,
                detail = error.detail,
                retryable = error.retryable,
            )
        }
        val data = root["data"] as? JsonArray ?: throw ModelClientException(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned no model list",
            retryable = false,
        )
        val models = ArrayList<RemoteModel>(data.size)
        for (element in data) {
            val model = element as? JsonObject ?: continue
            val id = model.jsonStringOrNull("id")?.trim().orEmpty()
            if (id.isEmpty()) continue
            models += RemoteModel(
                id = id,
                displayName = model.jsonStringOrNull("display_name")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() },
                ownedBy = null,
                contextWindow = model.positiveIntField(
                    "context_length",
                    "context_window",
                    "max_context_length",
                    "max_input_tokens",
                ),
                maxOutputTokens = model.positiveIntField(
                    "max_output_tokens",
                    "max_completion_tokens",
                ),
            )
        }
        val hasMore = (root["has_more"] as? JsonPrimitive)
            ?.contentOrNull
            ?.toBooleanStrictOrNull() == true
        return ModelsPage(
            models = models,
            hasMore = hasMore,
            lastId = root.jsonStringOrNull("last_id")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private data class ModelsPage(
        val models: List<RemoteModel>,
        val hasMore: Boolean,
        val lastId: String?,
    )

    private fun readErrorBody(response: Response): String? = try {
        response.peekBody(NetworkErrorMapper.MAX_ERROR_BODY_BYTES).use { body -> body.string() }
    } catch (failure: IOException) {
        null
    }

    /**
     * Maps an EventSource failure to terminal events. HTTP errors are mapped from their bounded
     * body; a successful non-event-stream response is handed to the non-streaming JSON parser
     * when the body looks like JSON, because some proxies ignore `stream=true` and return a
     * complete message instead of an SSE stream.
     */
    private fun mapSseFailure(
        t: Throwable?, response: Response?, secrets: List<String>, strictTools: Boolean,
    ): List<ChatEvent> {
        if (response != null && !response.isSuccessful) {
            val body = readErrorBody(response)
            return listOf(
                NetworkErrorMapper.mapHttp(response.code, body, secrets).toErrorEvent()
            )
        }
        if (response != null && response.isSuccessful && !isEventStream(response)) {
            return fallbackToBody(response, secrets, strictTools)
        }
        return listOf(mapTransportFailure(t, secrets).toErrorEvent())
    }

    private fun fallbackToBody(
        response: Response, secrets: List<String>, strictTools: Boolean,
    ): List<ChatEvent> {
        val body = readErrorBody(response)
        if (!body.isNullOrBlank()) {
            val parsed = AnthropicResponseDecoder.parse(body, secrets, strictTools)
            if (parsed.isNotEmpty()) return parsed
        }
        return listOf(
            ChatEvent.Error(
                kind = ChatErrorKind.UNKNOWN,
                detail = "The server returned an unsupported response",
                retryable = false,
            )
        )
    }

    private fun isEventStream(response: Response): Boolean =
        response.header("Content-Type")
            ?.trim()
            ?.startsWith("text/event-stream", ignoreCase = true) == true

    private fun mapTransportFailure(t: Throwable?, secrets: List<String>): ModelClientException {
        val cause = t ?: IOException("The stream failed")
        return when (cause) {
            is CancellationException -> throw cause
            is ModelClientException -> cause
            is IOException -> NetworkErrorMapper.mapThrowable(cause, secrets)
            else -> ModelClientException(
                kind = ChatErrorKind.UNKNOWN,
                detail = "The stream failed",
                retryable = false,
                cause = cause,
            )
        }
    }

    private fun Throwable.toStartErrorEvent(secrets: List<String>): ChatEvent.Error = when (this) {
        is ModelClientException -> toErrorEvent()
        is IOException -> NetworkErrorMapper.mapThrowable(this, secrets).toErrorEvent()
        else -> ChatEvent.Error(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The request could not be prepared",
            retryable = false,
        )
    }

    private fun ModelClientException.toErrorEvent(): ChatEvent.Error = ChatEvent.Error(
        kind = kind,
        detail = detail,
        httpCode = httpCode,
        retryable = retryable,
    )

    private suspend fun <T> Call.awaitResponse(
        secrets: List<String>,
        handler: (Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val failure = NetworkErrorMapper.mapThrowable(e, secrets)
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.failure(failure))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { r ->
                            if (continuation.isActive) {
                                continuation.resumeWith(Result.success(handler(r)))
                            }
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: ModelClientException) {
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(failure))
                        }
                    } catch (failure: IOException) {
                        val mapped = NetworkErrorMapper.mapThrowable(failure, secrets)
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(mapped))
                        }
                    } catch (failure: Exception) {
                        val mapped = ModelClientException(
                            kind = ChatErrorKind.UNKNOWN,
                            detail = "Unexpected network error",
                            retryable = false,
                            cause = failure,
                        )
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(mapped))
                        }
                    }
                }
            }
        )
    }

    internal fun clientFor(profile: ApiProfile, streaming: Boolean): OkHttpClient {
        val seconds = profile.timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS)
        return baseClient.newBuilder()
            .connectTimeout(seconds.toLong(), TimeUnit.SECONDS)
            .readTimeout(seconds.toLong(), TimeUnit.SECONDS)
            .writeTimeout(seconds.toLong(), TimeUnit.SECONDS)
            .callTimeout(if (streaming) 0L else seconds.toLong(), TimeUnit.SECONDS)
            .apply { if (streaming) addInterceptor(ModelStreamIngressInterceptor) }
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun secretsOf(profile: ApiProfile): List<String> {
        val secrets = ArrayList<String>(3)
        profile.apiKey?.let { key ->
            if (key.isNotBlank()) {
                secrets += key
                val trimmed = key.trim()
                if (trimmed.isNotEmpty() && trimmed != key) secrets += trimmed
            }
        }
        for ((name, value) in profile.customHeaders) {
            val normalized = name.trim()
            if (normalized.equals("Authorization", ignoreCase = true) ||
                normalized.equals("x-api-key", ignoreCase = true)
            ) {
                addAuthorizationSecrets(value, secrets)
            }
        }
        return secrets
    }

    private fun addAuthorizationSecrets(rawValue: String, secrets: MutableList<String>) {
        val value = rawValue.trim()
        if (value.length >= 2) secrets += value
        val separator = value.indexOf(' ')
        if (separator >= 0) {
            val token = value.substring(separator + 1).trim()
            if (token.length >= 2) secrets += token
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_TIMEOUT_SECONDS = 86_400
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private const val ANTHROPIC_VERSION_HEADER = "anthropic-version"
        private const val MODEL_PAGE_LIMIT = "1000"
        private const val MAX_MODEL_PAGES = 20
    }
}

private data class AnthropicPayloadMessage(
    val role: String,
    val wire: WireMessage? = null,
    val toolResults: List<WireMessage> = emptyList(),
)

private fun parseAnthropicArguments(raw: String): JsonObject {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return JsonObject(emptyMap())
    return try {
        Json.parseToJsonElement(trimmed) as? JsonObject ?: JsonObject(emptyMap())
    } catch (failure: Exception) {
        JsonObject(emptyMap())
    }
}

/** Result of feeding one Anthropic SSE event to [AnthropicStreamDecoder.handle]. */
internal sealed interface AnthropicStreamStep {
    data class Emit(val events: List<ChatEvent>) : AnthropicStreamStep
    data class Done(val events: List<ChatEvent>) : AnthropicStreamStep
    data object Ignore : AnthropicStreamStep
}

/**
 * Decodes the Anthropic Messages SSE event stream.
 *
 * Anthropic sends named events (`event: message_start` and `data: {...}`), and the JSON `type`
 * member repeats the event name. The SSE event field and JSON type are both accepted, with the
 * JSON type preferred when present so gateways that omit the `event:` line still work.
 *
 * Text and thinking deltas are forwarded as they arrive. Token usage is accumulated from
 * `message_start` (input tokens) and `message_delta` (output tokens) and emitted once, right
 * before the terminal [ChatEvent.Finish], when `message_stop` arrives.
 */
internal class AnthropicStreamDecoder(
    private val secrets: List<String>,
    private val strictTools: Boolean = false,
) {
    private var toolEnvelopeValid = true
    var finishReason: String? = null
        private set
    var responseId: String? = null
        private set

    private var inputTokens: Int? = null
    private var outputTokens: Int? = null
    private var cachedInputTokens: Int? = null
    private var sawValidData = false
    private var done = false
    private val pendingToolUses = LinkedHashMap<Int, PendingToolUse>()
    private var toolCallsEmitted = false

    private class PendingToolUse(
        val id: String,
        val name: String,
        val initialInput: JsonObject?,
    ) {
        val partialJson = StringBuilder()
    }

    fun handle(eventType: String?, data: String): AnthropicStreamStep {
        if (done) return AnthropicStreamStep.Ignore
        val trimmed = data.trim()
        val eventName = eventType?.trim()?.takeIf { it.isNotEmpty() }
        if (strictTools && trimmed.isNotEmpty() && !validToolEnvelope(trimmed)) {
            toolEnvelopeValid = false
        }
        if (!toolEnvelopeValid && pendingToolUses.isNotEmpty()) {
            done = true
            pendingToolUses.clear()
            return AnthropicStreamStep.Done(listOf(malformedToolEnvelope()))
        }
        val root = if (trimmed.isEmpty()) {
            null
        } else {
            try {
                Json.parseToJsonElement(trimmed) as? JsonObject
            } catch (failure: Exception) {
                null
            }
        }
        if (trimmed.isNotEmpty() && root == null) {
            // Malformed data frames are ignored, except a malformed `error` event which must
            // still terminate the stream instead of hanging or silently retrying.
            return if (eventName?.lowercase() == "error") {
                done = true
                AnthropicStreamStep.Done(listOf(serverErrorEvent(null)))
            } else {
                AnthropicStreamStep.Ignore
            }
        }
        val jsonType = root?.jsonStringOrNull("type")?.trim()?.takeIf { it.isNotEmpty() }
        val type = jsonType ?: eventName ?: return AnthropicStreamStep.Ignore
        if (!toolEnvelopeValid && type == "content_block_start" &&
            (root?.get("content_block") as? JsonObject)?.jsonStringOrNull("type")?.trim() == "tool_use"
        ) {
            done = true
            pendingToolUses.clear()
            return AnthropicStreamStep.Done(listOf(malformedToolEnvelope()))
        }
        captureResponseId(root)
        val errorElement = root?.get("error")
        if (type == "error" ||
            eventName?.lowercase() == "error" ||
            (errorElement != null && errorElement !is JsonNull)
        ) {
            done = true
            return AnthropicStreamStep.Done(listOf(serverErrorEvent(root)))
        }
        return when (type) {
            "message_start" -> {
                sawValidData = true
                root?.let(::applyMessageStart)
                AnthropicStreamStep.Ignore
            }
            "content_block_start" -> {
                sawValidData = true
                if (root == null) AnthropicStreamStep.Ignore else contentBlockStart(root)
            }
            "content_block_delta" -> {
                sawValidData = true
                if (root == null) AnthropicStreamStep.Ignore else contentBlockDelta(root)
            }
            "content_block_stop" -> {
                sawValidData = true
                AnthropicStreamStep.Ignore
            }
            "message_delta" -> {
                sawValidData = true
                root?.let(::applyMessageDelta)
                if (finishReason != null) {
                    takeToolCallEvent()?.let { AnthropicStreamStep.Emit(listOf(it)) }
                        ?: AnthropicStreamStep.Ignore
                } else {
                    AnthropicStreamStep.Ignore
                }
            }
            "message_stop" -> {
                sawValidData = true
                done = true
                val events = ArrayList<ChatEvent>(3)
                root?.let { obj -> (obj["usage"] as? JsonObject)?.let(::applyUsage) }
                takeToolCallEvent()?.let { events += it }
                currentUsage()?.let { usage -> events += ChatEvent.UsageUpdated(usage) }
                events += ChatEvent.Finish(finishReason)
                AnthropicStreamStep.Done(events)
            }
            "ping" -> AnthropicStreamStep.Ignore
            else -> AnthropicStreamStep.Ignore
        }
    }

    private fun captureResponseId(root: JsonObject?) {
        if (responseId != null || root == null) return
        val message = root["message"] as? JsonObject
        responseId = (message?.jsonStringOrNull("id")
            ?: root.jsonStringOrNull("response_id")
            ?: root.jsonStringOrNull("request_id")
            ?: root.jsonStringOrNull("id"))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * A compatible server may close the body after a stop_reason without `message_stop`.
     * Without either completion signal, preserve forwarded content and known token counts
     * but report an interruption; never release pending tool arguments on abrupt EOF.
     */
    fun eofEvents(): List<ChatEvent> {
        if (done) return emptyList()
        done = true
        return if (sawValidData) {
            val events = ArrayList<ChatEvent>(3)
            if (finishReason != null) {
                takeToolCallEvent()?.let { events += it }
            } else {
                pendingToolUses.clear()
            }
            currentUsage()?.let { usage -> events += ChatEvent.UsageUpdated(usage) }
            events += if (finishReason != null) {
                ChatEvent.Finish(finishReason)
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
                )
            )
        }
    }

    private fun applyMessageStart(root: JsonObject) {
        val message = root["message"] as? JsonObject
        val usage = (root["usage"] as? JsonObject) ?: (message?.get("usage") as? JsonObject)
        if (usage != null) applyUsage(usage)
        val stopReason = message?.jsonStringOrNull("stop_reason") ?: root.jsonStringOrNull("stop_reason")
        if (!stopReason.isNullOrBlank() && finishReason == null) {
            finishReason = mapAnthropicStopReason(stopReason)
        }
    }

    private fun contentBlockStart(root: JsonObject): AnthropicStreamStep {
        val block = root["content_block"] as? JsonObject ?: return AnthropicStreamStep.Ignore
        val events = ArrayList<ChatEvent>(1)
        when (block.jsonStringOrNull("type")?.trim()) {
            "text" -> block.jsonStringOrNull("text")
                ?.takeIf { it.isNotEmpty() }
                ?.let { events += ChatEvent.TextDelta(it) }
            "thinking" -> block.jsonStringOrNull("thinking")
                ?.takeIf { it.isNotEmpty() }
                ?.let { events += ChatEvent.ReasoningDelta(it) }
            "tool_use" -> {
                val index = root.jsonIntOrNull("index") ?: pendingToolUses.size
                val name = block.jsonStringOrNull("name")
                if (name.isNullOrBlank() || index in pendingToolUses) {
                    done = true
                    pendingToolUses.clear()
                    return AnthropicStreamStep.Done(listOf(malformedToolEnvelope()))
                }
                pendingToolUses[index] = PendingToolUse(
                    id = block.jsonStringOrNull("id").orEmpty(),
                    name = name,
                    initialInput = (block["input"] as? JsonObject)
                        ?.takeIf { it.isNotEmpty() },
                )
            }
        }
        return if (events.isEmpty()) AnthropicStreamStep.Ignore else AnthropicStreamStep.Emit(events)
    }

    private fun contentBlockDelta(root: JsonObject): AnthropicStreamStep {
        val delta = root["delta"] as? JsonObject ?: return AnthropicStreamStep.Ignore
        return when (delta.jsonStringOrNull("type")?.trim()) {
            "text_delta" -> delta.jsonStringOrNull("text")
                ?.takeIf { it.isNotEmpty() }
                ?.let { AnthropicStreamStep.Emit(listOf(ChatEvent.TextDelta(it))) }
                ?: AnthropicStreamStep.Ignore
            "thinking_delta" -> delta.jsonStringOrNull("thinking")
                ?.takeIf { it.isNotEmpty() }
                ?.let { AnthropicStreamStep.Emit(listOf(ChatEvent.ReasoningDelta(it))) }
                ?: AnthropicStreamStep.Ignore
            "signature_delta" -> AnthropicStreamStep.Ignore
            "input_json_delta" -> {
                val index = root.jsonIntOrNull("index")
                    ?: pendingToolUses.keys.lastOrNull()
                val pending = index?.let { pendingToolUses[it] }
                if (pending != null) {
                    delta.jsonStringOrNull("partial_json")
                        ?.let { pending.partialJson.append(it) }
                }
                AnthropicStreamStep.Ignore
            }
            else -> AnthropicStreamStep.Ignore
        }
    }

    private fun takeToolCallEvent(): ChatEvent.ToolCall? {
        if (toolCallsEmitted) return null
        val calls = ArrayList<WireToolCall>(pendingToolUses.size)
        for ((index, pending) in pendingToolUses) {
            val partial = pending.partialJson.toString().trim()
            val arguments = when {
                partial.isNotEmpty() -> partial
                pending.initialInput != null -> pending.initialInput.toString()
                else -> "{}"
            }
            calls += WireToolCall(
                id = pending.id.ifBlank { "call_$index" },
                name = pending.name,
                arguments = arguments,
            )
        }
        if (calls.isEmpty()) return null
        toolCallsEmitted = true
        return ChatEvent.ToolCall(calls)
    }

    private fun applyMessageDelta(root: JsonObject) {
        val delta = root["delta"] as? JsonObject
        val stopReason = delta?.jsonStringOrNull("stop_reason") ?: root.jsonStringOrNull("stop_reason")
        if (!stopReason.isNullOrBlank()) {
            finishReason = mapAnthropicStopReason(stopReason)
        }
        (root["usage"] as? JsonObject)?.let(::applyUsage)
    }

    private fun applyUsage(usage: JsonObject) {
        usage.jsonIntOrNull("input_tokens")?.let { inputTokens = it }
        usage.jsonIntOrNull("output_tokens")?.let { outputTokens = it }
        usage.jsonIntOrNull("cache_read_input_tokens")?.let { cachedInputTokens = it }
    }

    private fun currentUsage(): TokenUsage? {
        val input = inputTokens
        val output = outputTokens
        val cached = cachedInputTokens
        if (input == null && output == null && cached == null) return null
        return TokenUsage(
            promptTokens = input,
            completionTokens = output,
            totalTokens = (input ?: 0) + (output ?: 0),
            reasoningTokens = null,
            cachedTokens = cached,
        )
    }

    private fun serverErrorEvent(root: JsonObject?): ChatEvent.Error {
        if (root != null) {
            NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { return it }
            val message = root.jsonStringOrNull("message") ?: root.jsonStringOrNull("detail")
            if (!message.isNullOrBlank()) {
                val detail = NetworkErrorMapper.sanitizeDetail(message, secrets)
                if (detail != null) {
                    return ChatEvent.Error(
                        kind = ChatErrorKind.UNKNOWN,
                        detail = detail,
                        retryable = false,
                    )
                }
            }
        }
        return ChatEvent.Error(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned an error",
            retryable = false,
        )
    }
}

/**
 * Non-streaming Messages response parser, used as a fallback when a server answers a
 * `stream=true` request with a plain JSON body instead of an SSE stream.
 */
internal object AnthropicResponseDecoder {
    fun parse(
        body: String, secrets: List<String>, strictTools: Boolean = false,
    ): List<ChatEvent> {
        val root = try {
            Json.parseToJsonElement(body.trim()) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return listOf(errorEvent("The server returned an unreadable response"))
        NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { error -> return listOf(error) }
        val content = root["content"] as? JsonArray
            ?: return listOf(errorEvent("The server returned an unreadable response"))
        if (strictTools && content.any {
                (it as? JsonObject)?.jsonStringOrNull("type")?.trim() == "tool_use"
            } && !validToolEnvelope(body.trim())
        ) return listOf(malformedToolEnvelope())
        val events = ArrayList<ChatEvent>(5)
        val toolCalls = ArrayList<WireToolCall>()
        for (element in content) {
            val block = element as? JsonObject ?: continue
            when (block.jsonStringOrNull("type")?.trim()) {
                "text" -> block.jsonStringOrNull("text")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { events += ChatEvent.TextDelta(it) }
                "thinking" -> block.jsonStringOrNull("thinking")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { events += ChatEvent.ReasoningDelta(it) }
                "tool_use" -> {
                    val name = block.jsonStringOrNull("name")?.trim().orEmpty()
                    if (name.isEmpty()) return listOf(malformedToolEnvelope())
                    toolCalls += WireToolCall(
                        id = block.jsonStringOrNull("id")
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: "call_${toolCalls.size}",
                        name = name,
                        arguments = (block["input"] as? JsonObject)?.toString() ?: "{}",
                    )
                }
            }
        }
        if (toolCalls.isNotEmpty()) {
            events += ChatEvent.ToolCall(toolCalls)
        }
        (root["usage"] as? JsonObject)?.let { usage ->
            val input = usage.jsonIntOrNull("input_tokens")
            val output = usage.jsonIntOrNull("output_tokens")
            val cached = usage.jsonIntOrNull("cache_read_input_tokens")
            if (input != null || output != null || cached != null) {
                events += ChatEvent.UsageUpdated(
                    TokenUsage(
                        promptTokens = input,
                        completionTokens = output,
                        totalTokens = (input ?: 0) + (output ?: 0),
                        reasoningTokens = null,
                        cachedTokens = cached,
                    )
                )
            }
        }
        events += ChatEvent.Finish(mapAnthropicStopReason(root.jsonStringOrNull("stop_reason")))
        return events
    }

    private fun errorEvent(detail: String): ChatEvent.Error = ChatEvent.Error(
        kind = ChatErrorKind.UNKNOWN,
        detail = detail,
        retryable = false,
    )
}

internal fun mapAnthropicStopReason(raw: String?): String? {
    val reason = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (reason.lowercase()) {
        "end_turn", "stop_sequence" -> "stop"
        "max_tokens" -> "length"
        "tool_use" -> "tool_use"
        "refusal" -> "refusal"
        "pause_turn" -> "pause_turn"
        else -> reason
    }
}

private fun JsonObject.jsonIntOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
