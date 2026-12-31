package com.lightchat.app.network.openai

import com.lightchat.app.network.readBoundedModelJson
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.MODEL_STREAM_EVENT_BUFFER
import com.lightchat.app.network.ModelStreamIngressInterceptor
import com.lightchat.app.network.ModelStreamDelivery
import com.lightchat.app.network.isModelStreamFrameLimitFailure
import com.lightchat.app.network.modelStreamFrameLimitError
import com.lightchat.app.network.closeModelStreamFailureResponse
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
import com.lightchat.app.network.malformedToolEnvelope
import com.lightchat.app.network.openRouterCapabilitiesJson
import com.lightchat.app.network.positiveIntField
import com.lightchat.app.network.toDataUrl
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
 * OpenAI Responses API client (`POST {base}/responses`, `GET {base}/models`).
 *
 * Request policy: `store=false` (no server-side response retention), system messages are lifted
 * into the top-level `instructions` field and the remaining turns are sent as Responses `input`
 * entries. The API key is only ever sent as `Authorization: Bearer <key>` when configured; it is
 * never placed in a URL. Protocol headers (`Content-Type`, `Accept`) and a configured API key's
 * `Authorization` header cannot be overridden by custom headers. A custom `Authorization` header
 * is still honored when no API key is configured, matching [OpenAIChatCompletionsClient].
 *
 * Failure contract:
 * - [streamChat] emits [ChatEvent.RequestStarted] once the request URL/headers/payload are valid,
 *   followed by deltas and exactly one terminal event ([ChatEvent.Finish] or [ChatEvent.Error]);
 *   validation failures emit only a single [ChatEvent.Error]. Coroutine cancellation propagates.
 * - [listModels] throws [ModelClientException] (invalid URL/headers are [ChatErrorKind.INVALID_REQUEST]).
 * - [testConnection] catches failures and reports them in [ConnectionTestResult].
 *
 * Every request uses a derived [OkHttpClient] that shares the pool and dispatcher with
 * [baseClient]; streaming has no whole-call timeout, while models/testConnection keep one.
 * Redirects are never followed so credentials cannot be forwarded to another origin.
 */
internal class OpenAIResponsesClient(
    private val baseClient: OkHttpClient,
) {
    fun streamChat(request: ChatRequest): Flow<ChatEvent> = callbackFlow {
        val delivery = ModelStreamDelivery(this)
        val profile = request.profile
        val secrets = secretsOf(profile)
        val decoder = OpenAIResponsesStreamDecoder(secrets)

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

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                if (closed) return
                if (data.isNotEmpty()) attempt?.noteData()
                if (request.trackTimings && data.isNotEmpty() &&
                    firstChunkSent.compareAndSet(false, true)
                ) {
                    if (!delivery.send(ChatEvent.FirstChunk)) return
                }
                val step = try {
                    decoder.handle(data, type)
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
                    is ResponsesStreamStep.Emit -> {
                        for (event in step.events) {
                            if (closed) return
                            attempt?.noteEvent(event)
                            if (!delivery.send(event)) return
                        }
                    }
                    is ResponsesStreamStep.Done -> { step.events.forEach { attempt?.noteEvent(it) }; finishAll(step.events) }
                    ResponsesStreamStep.Ignore -> Unit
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
                finishAll(mapSseFailure(t, response, secrets))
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
        val endpointUrl = EndpointUrl.resolve(
            profile.baseUrl,
            profile.allowInsecureHttp,
            EndpointUrl.MODELS_PATH,
        )
        val client = clientFor(profile, streaming = false)

        val models = ArrayList<RemoteModel>()
        val seenIds = HashSet<String>()
        val seenCursors = HashSet<String>()
        var pages = 0
        var cursor: String? = null

        while (pages < MAX_MODEL_PAGES) {
            val activeCursor = cursor
            val url = if (activeCursor == null) {
                endpointUrl
            } else {
                endpointUrl.newBuilder()
                    .addQueryParameter(MODEL_CURSOR_PARAM, activeCursor)
                    .build()
            }
            val request = buildModelsRequest(profile, url)
            val page = client.newCall(request).awaitResponse(secrets) { response ->
                parseModelsPage(response, secrets)
            }
            for (model in page.models) {
                if (seenIds.add(model.id)) models += model
            }
            pages += 1
            val next = page.nextCursor ?: break
            if (!seenCursors.add(next)) break
            cursor = next
        }
        return models
    }

    suspend fun testConnection(profile: ApiProfile): ConnectionTestResult {
        val secrets = secretsOf(profile)
        return try {
            val startedAt = System.nanoTime()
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
            ConnectionTestResult(ok = false, message = failure.message ?: "Connection failed")
        } catch (failure: Exception) {
            val mapped = NetworkErrorMapper.mapThrowable(failure, secrets)
            ConnectionTestResult(ok = false, message = mapped.message ?: "Connection failed")
        }
    }

    private fun buildChatRequest(request: ChatRequest): Request {
        val url = EndpointUrl.resolve(
            request.profile.baseUrl,
            request.profile.allowInsecureHttp,
            EndpointUrl.RESPONSES_PATH,
        )
        val payload = buildPayload(request)
        return try {
            val builder = Request.Builder()
                .url(url)
                .applyProtocolHeaders(request.profile, accept = "text/event-stream")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            // OpenCode gateways require a stable per-conversation session header; a nonblank
            // custom header or non-gateway endpoint is left untouched by OpenCodeSession.
            OpenCodeSession.apply(builder, url, request.profile, request.conversationId).build()
        } catch (failure: IllegalArgumentException) {
            throw ModelClientException(
                kind = ChatErrorKind.INVALID_REQUEST,
                detail = "The request headers are invalid",
                retryable = false,
                cause = failure,
            )
        }
    }

    private fun buildModelsRequest(profile: ApiProfile, url: HttpUrl): Request = try {
        Request.Builder()
            .url(url)
            .applyProtocolHeaders(profile, accept = "application/json")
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

    internal fun buildPayload(request: ChatRequest): String {
        val instructions = request.messages
            .asSequence()
            .filter { it.role.trim().equals("system", ignoreCase = true) }
            .map { it.content }
            .filter { it.isNotBlank() }
            .joinToString("\n")

        val input = buildJsonArray {
            for (message in request.messages) {
                val role = message.role.trim()
                if (role.equals("system", ignoreCase = true)) continue
                when {
                    role.equals("assistant", ignoreCase = true) && message.toolCalls.isNotEmpty() -> {
                        for (call in message.toolCalls) {
                            add(
                                buildJsonObject {
                                    put("type", "function_call")
                                    put("call_id", call.id)
                                    put("name", call.name)
                                    put("arguments", call.arguments)
                                }
                            )
                        }
                        if (message.content.isNotBlank()) {
                            add(
                                buildJsonObject {
                                    put("role", message.role)
                                    put("content", message.content)
                                }
                            )
                        }
                    }
                    role.equals("tool", ignoreCase = true) -> {
                        add(
                            buildJsonObject {
                                put("type", "function_call_output")
                                put("call_id", message.toolCallId.orEmpty())
                                put("output", message.content)
                            }
                        )
                    }
                    else -> {
                        val hasImages = role.equals("user", ignoreCase = true) &&
                            message.images.isNotEmpty()
                        add(
                            buildJsonObject {
                                put("role", message.role)
                                if (hasImages) {
                                    put(
                                        "content",
                                        buildJsonArray {
                                            if (message.content.isNotBlank()) {
                                                add(
                                                    buildJsonObject {
                                                        put("type", "input_text")
                                                        put("text", message.content)
                                                    }
                                                )
                                            }
                                            for (image in message.images) {
                                                add(
                                                    buildJsonObject {
                                                        put("type", "input_image")
                                                        put("image_url", image.toDataUrl())
                                                    }
                                                )
                                            }
                                        },
                                    )
                                } else {
                                    put("content", message.content)
                                }
                            }
                        )
                    }
                }
            }
        }
        return buildJsonObject {
            put("model", request.modelId)
            put("stream", true)
            // Privacy: Responses are not retained server-side for later retrieval.
            put("store", false)
            if (instructions.isNotEmpty()) put("instructions", instructions)
            put("input", input)
            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in request.tools) {
                            add(
                                buildJsonObject {
                                    put("type", "function")
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("parameters", tool.parameters)
                                }
                            )
                        }
                    },
                )
            }
            if (request.requireToolCall) put("tool_choice", "required")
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
            request.maxOutputTokens?.let { maxTokens -> put("max_output_tokens", maxTokens) }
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
            request.thinkingLevel.openAiValue?.let { effort ->
                put("reasoning", buildJsonObject { put("effort", effort) })
            }
        }.toString()
    }

    private fun Request.Builder.applyProtocolHeaders(profile: ApiProfile, accept: String): Request.Builder {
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
            // Protocol headers are set above and must never be overridden by custom headers.
            if (
                name.equals("Content-Type", ignoreCase = true) ||
                name.equals("Accept", ignoreCase = true)
            ) {
                continue
            }
            // A configured API key always wins over a custom Authorization header. When no key
            // is configured, a custom Authorization header is preserved (chat client behavior).
            if (apiKey.isNotEmpty() && name.equals("Authorization", ignoreCase = true)) {
                continue
            }
            header(name, rawValue.trim())
        }
        if (apiKey.isNotEmpty()) {
            header("Authorization", "Bearer $apiKey")
        }
        return this
    }

    internal fun clientFor(profile: ApiProfile, streaming: Boolean): OkHttpClient {
        val seconds = profile.timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS)
        return baseClient.newBuilder()
            .connectTimeout(seconds.toLong(), TimeUnit.SECONDS)
            .readTimeout(seconds.toLong(), TimeUnit.SECONDS)
            .writeTimeout(seconds.toLong(), TimeUnit.SECONDS)
            // A streaming answer may outlive timeoutSeconds while tokens keep arriving;
            // models/testConnection keep a bound on the whole exchange.
            .callTimeout(if (streaming) 0L else seconds.toLong(), TimeUnit.SECONDS)
            .apply { if (streaming) addInterceptor(ModelStreamIngressInterceptor) }
            // Auth/custom headers must not be forwarded to another origin via a redirect.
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
            if (name.trim().equals("Authorization", ignoreCase = true)) {
                addAuthorizationSecrets(value, secrets)
            }
        }
        return secrets
    }

    private fun addAuthorizationSecrets(rawValue: String, secrets: MutableList<String>) {
        val value = rawValue.trim()
        if (value.isEmpty()) return
        if (value.length >= 2) secrets += value
        val separator = value.indexOfFirst { it.isWhitespace() }
        if (separator >= 0) {
            val credential = value.substring(separator + 1).trim()
            if (credential.length >= 2 && credential != value) secrets += credential
        }
    }

    private fun parseModelsPage(response: Response, secrets: List<String>): ModelsPage {
        if (!response.isSuccessful) {
            throw NetworkErrorMapper.mapHttp(response.code, readErrorBody(response), secrets)
        }
        val body = response.body.readBoundedModelJson()
        val root = try {
            Json.parseToJsonElement(body.trim()) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: throw ModelClientException(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned an unreadable model list",
            retryable = false,
        )

        NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { error ->
            throw ModelClientException(kind = error.kind, detail = error.detail, retryable = error.retryable)
        }

        val data = root["data"] as? JsonArray ?: throw ModelClientException(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The server returned no model list",
            retryable = false,
        )
        val models = data.mapNotNull { element ->
            val model = element as? JsonObject ?: return@mapNotNull null
            val id = model.jsonStringOrNull("id")?.trim().orEmpty()
            if (id.isEmpty()) return@mapNotNull null
            val displayName = model.jsonStringOrNull("display_name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: model.jsonStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }
            RemoteModel(
                id = id,
                displayName = displayName,
                ownedBy = model.jsonStringOrNull("owned_by")?.trim()?.takeIf { it.isNotEmpty() },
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
                capabilitiesJson = model.openRouterCapabilitiesJson(),
            )
        }
        return ModelsPage(models, nextCursorFrom(root, data))
    }

    private fun nextCursorFrom(root: JsonObject, data: JsonArray): String? {
        val hasMore = (root["has_more"] as? JsonPrimitive)
            ?.contentOrNull
            ?.trim()
            ?.let { it.equals("true", ignoreCase = true) }
        val explicitCursor = root.jsonStringOrNull("next_cursor")?.trim()?.takeIf { it.isNotEmpty() }
            ?: root.jsonStringOrNull("after")?.trim()?.takeIf { it.isNotEmpty() }
        val lastIdCursor = root.jsonStringOrNull("last_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: (data.lastOrNull() as? JsonObject)?.jsonStringOrNull("id")?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            hasMore == false -> null
            hasMore == true -> lastIdCursor ?: explicitCursor
            else -> explicitCursor
        }
    }

    private fun readErrorBody(response: Response): String? = try {
        response.peekBody(NetworkErrorMapper.MAX_ERROR_BODY_BYTES).use { body -> body.string() }
    } catch (failure: IOException) {
        null
    }

    private fun mapSseFailure(t: Throwable?, response: Response?, secrets: List<String>): List<ChatEvent> =
        try {
            when {
                response != null && !response.isSuccessful -> {
                    val mapped = NetworkErrorMapper.mapHttp(response.code, readErrorBody(response), secrets)
                    listOf(mapped.toErrorEvent())
                }
                response != null && response.isSuccessful && !isEventStream(response) -> {
                    fallbackToBody(response, secrets)
                }
                else -> listOf(mapTransportFailure(t, secrets).toErrorEvent())
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ModelClientException) {
            listOf(failure.toErrorEvent())
        } catch (failure: IOException) {
            listOf(NetworkErrorMapper.mapThrowable(failure, secrets).toErrorEvent())
        } catch (failure: Exception) {
            listOf(
                ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The stream failed",
                    retryable = false,
                )
            )
        }

    private fun fallbackToBody(response: Response, secrets: List<String>): List<ChatEvent> {
        val body = readErrorBody(response)
        if (!body.isNullOrBlank()) {
            val parsed = OpenAIResponsesResponseDecoder.parse(body, secrets)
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

    private fun isEventStream(response: Response): Boolean {
        val contentType = response.header("Content-Type")?.trim() ?: return false
        return contentType.startsWith("text/event-stream", ignoreCase = true)
    }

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
        is CancellationException -> throw this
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

    private suspend fun <T> Call.awaitResponse(secrets: List<String>, handler: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                try {
                    cancel()
                } catch (_: Throwable) {
                    // Cancellation cleanup must not fail.
                }
            }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    continuation.resumeWith(Result.failure(NetworkErrorMapper.mapThrowable(e, secrets)))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!continuation.isActive) {
                        response.close()
                        return
                    }
                    val outcome = try {
                        Result.success(response.use(handler))
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                    if (!continuation.isActive) return
                    outcome.fold(
                        onSuccess = { value -> continuation.resumeWith(Result.success(value)) },
                        onFailure = { failure ->
                            when (failure) {
                                is CancellationException -> continuation.cancel(failure)
                                is ModelClientException -> continuation.resumeWith(Result.failure<T>(failure))
                                is IOException -> continuation.resumeWith(
                                    Result.failure<T>(NetworkErrorMapper.mapThrowable(failure, secrets))
                                )
                                else -> continuation.resumeWith(
                                    Result.failure<T>(
                                        ModelClientException(
                                            kind = ChatErrorKind.UNKNOWN,
                                            detail = "Unexpected network error",
                                            retryable = false,
                                            cause = failure,
                                        )
                                    )
                                )
                            }
                        },
                    )
                }
            })
        }

    private data class ModelsPage(
        val models: List<RemoteModel>,
        val nextCursor: String? = null,
    )

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_TIMEOUT_SECONDS = 86_400
        const val MAX_MODEL_PAGES = 20
        const val MODEL_CURSOR_PARAM = "after"
    }
}

/** Result of feeding one Responses SSE `data` payload to [OpenAIResponsesStreamDecoder.handle]. */
internal sealed interface ResponsesStreamStep {
    data class Emit(val events: List<ChatEvent>) : ResponsesStreamStep
    data class Done(val events: List<ChatEvent>) : ResponsesStreamStep
    data object Ignore : ResponsesStreamStep
}

/**
 * Decodes the OpenAI Responses SSE event stream.
 *
 * Only content-bearing events are surfaced: `response.output_text.delta` becomes
 * [ChatEvent.TextDelta]; `response.reasoning_summary_text.delta` and
 * `response.reasoning_text.delta` become [ChatEvent.ReasoningDelta]. Completed/done/lifecycle
 * events (`response.output_text.done`, `response.content_part.done`, `response.created`, ...)
 * are ignored so text already streamed via deltas is never duplicated.
 *
 * `response.completed` and `response.incomplete` emit usage (from the nested response object)
 * followed by exactly one [ChatEvent.Finish]; `response.failed` and `error` events emit one
 * sanitized [ChatEvent.Error]. Refusal events (`response.refusal.delta`/`.done`) are never
 * emitted as assistant text: they terminate with a sanitized error. Malformed frames are
 * ignored. EOF without a terminal response event or `[DONE]` reports an interruption when
 * partial data arrived, or an unreadable-response error otherwise. Once terminated, later
 * frames and EOF are ignored.
 *
 * Function calls are accumulated from `response.output_item.added` / `.done`,
 * `response.function_call_arguments.delta` and `response.function_call_arguments.done`.
 * Terminal completion events (and `[DONE]`) emit a single [ChatEvent.ToolCall] with the
 * assembled arguments before [ChatEvent.Finish]; completed `response.output` function_call
 * items take precedence over streamed deltas. A stream that only produces function calls is
 * valid data, and the tool-call event is never emitted twice.
 */
internal class OpenAIResponsesStreamDecoder(private val secrets: List<String>) {
    private class PendingFunctionCall(
        var itemId: String? = null,
        var callId: String? = null,
        var name: String? = null,
    ) {
        var addedArguments: String? = null
        var doneArguments: String? = null
        var finalArguments: String? = null
        var sawDelta = false
        val deltaArguments = StringBuilder()

        fun arguments(): String = finalArguments
            ?: doneArguments
            ?: (if (sawDelta) deltaArguments.toString() else null)
            ?: addedArguments
            ?: ""

        fun toWireToolCall(): WireToolCall = WireToolCall(
            id = callId?.takeIf { it.isNotBlank() } ?: itemId.orEmpty(),
            name = name.orEmpty(),
            arguments = arguments(),
        )
    }

    private var sawValidData = false
    private var terminated = false
    private var toolCallEmitted = false
    var responseId: String? = null
        private set
    private val pendingCalls = ArrayList<PendingFunctionCall>()
    private val callsByKey = HashMap<String, PendingFunctionCall>()

    fun handle(data: String, sseType: String? = null): ResponsesStreamStep {
        if (terminated) return ResponsesStreamStep.Ignore
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return ResponsesStreamStep.Ignore
        if (trimmed == "[DONE]") {
            terminated = true
            if (!sawValidData) {
                return ResponsesStreamStep.Done(listOf(emptyResponseError()))
            }
            val events = ArrayList<ChatEvent>(2)
            toolCallEvent()?.let { events += it }
            events += ChatEvent.Finish(null)
            return ResponsesStreamStep.Done(events)
        }

        val root = try {
            Json.parseToJsonElement(trimmed) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return ResponsesStreamStep.Ignore
        captureResponseId(root)

        NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { error ->
            terminated = true
            return ResponsesStreamStep.Done(listOf(error))
        }

        val eventType = root.jsonStringOrNull("type")?.trim()?.takeIf { it.isNotEmpty() }
            ?: sseType?.trim()?.takeIf { it.isNotEmpty() }

        return when (eventType) {
            "response.output_text.delta" -> {
                val delta = root.jsonStringOrNull("delta").orEmpty()
                if (delta.isEmpty()) {
                    ResponsesStreamStep.Ignore
                } else {
                    sawValidData = true
                    ResponsesStreamStep.Emit(listOf(ChatEvent.TextDelta(delta)))
                }
            }
            "response.reasoning_summary_text.delta",
            "response.reasoning_text.delta" -> {
                val delta = root.jsonStringOrNull("delta").orEmpty()
                if (delta.isEmpty()) {
                    ResponsesStreamStep.Ignore
                } else {
                    sawValidData = true
                    ResponsesStreamStep.Emit(listOf(ChatEvent.ReasoningDelta(delta)))
                }
            }
            "response.refusal.delta", "response.refusal.done" -> {
                terminated = true
                ResponsesStreamStep.Done(listOf(refusalError()))
            }
            "response.output_item.added", "response.output_item.done" -> {
                val item = root["item"] as? JsonObject
                if (item != null && item.jsonStringOrNull("type") == "function_call") {
                    val call = resolveCall(
                        itemId = item.jsonStringOrNull("id")?.takeIf { it.isNotBlank() },
                        callId = item.jsonStringOrNull("call_id")?.takeIf { it.isNotBlank() },
                    )
                    item.jsonStringOrNull("name")?.takeIf { it.isNotBlank() }?.let { call.name = it }
                    val arguments = item.jsonStringOrNull("arguments")
                    if (arguments != null) {
                        if (eventType == "response.output_item.added") {
                            call.addedArguments = arguments
                        } else {
                            call.doneArguments = arguments
                        }
                    }
                    sawValidData = true
                }
                ResponsesStreamStep.Ignore
            }
            "response.function_call_arguments.delta" -> {
                val delta = root.jsonStringOrNull("delta").orEmpty()
                val itemId = root.jsonStringOrNull("item_id")?.takeIf { it.isNotBlank() }
                val callId = root.jsonStringOrNull("call_id")?.takeIf { it.isNotBlank() }
                val call = when {
                    itemId != null || callId != null -> resolveCall(itemId, callId)
                    else -> pendingCalls.lastOrNull()
                }
                if (call != null) {
                    root.jsonStringOrNull("name")?.takeIf { it.isNotBlank() }?.let { call.name = it }
                    if (delta.isNotEmpty()) {
                        call.deltaArguments.append(delta)
                        call.sawDelta = true
                    }
                    sawValidData = true
                }
                ResponsesStreamStep.Ignore
            }
            "response.function_call_arguments.done" -> {
                val itemId = root.jsonStringOrNull("item_id")?.takeIf { it.isNotBlank() }
                val callId = root.jsonStringOrNull("call_id")?.takeIf { it.isNotBlank() }
                val call = when {
                    itemId != null || callId != null -> resolveCall(itemId, callId)
                    else -> pendingCalls.lastOrNull()
                }
                if (call != null) {
                    root.jsonStringOrNull("name")?.takeIf { it.isNotBlank() }?.let { call.name = it }
                    root.jsonStringOrNull("arguments")?.let { call.doneArguments = it }
                    sawValidData = true
                }
                ResponsesStreamStep.Ignore
            }
            "response.completed", "response.incomplete" -> {
                val events = terminalCompletionEvents(root, incomplete = eventType == "response.incomplete")
                terminated = true
                ResponsesStreamStep.Done(events)
            }
            "response.failed" -> {
                terminated = true
                ResponsesStreamStep.Done(listOf(errorFromFailedResponse(root)))
            }
            "error" -> {
                terminated = true
                ResponsesStreamStep.Done(
                    listOf(errorFromEventPayload(root, "The server returned an error"))
                )
            }
            else -> ResponsesStreamStep.Ignore
        }
    }

    private fun captureResponseId(root: JsonObject) {
        if (responseId != null) return
        val responseObject = root["response"] as? JsonObject
        responseId = (responseObject?.jsonStringOrNull("id")
            ?: root.jsonStringOrNull("response_id")
            ?: root.jsonStringOrNull("id")
            ?: root.jsonStringOrNull("request_id"))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun eofEvents(): List<ChatEvent> {
        if (terminated) return emptyList()
        terminated = true
        if (!sawValidData) return listOf(emptyResponseError())
        // No response-level completion: even a completed argument item cannot authorize
        // the tool round. Already forwarded text and reasoning remain with the consumer.
        pendingCalls.clear()
        callsByKey.clear()
        return listOf(
            ChatEvent.Error(
                kind = ChatErrorKind.NETWORK,
                detail = "The response stream ended before completion",
                retryable = true,
                interrupted = true,
            ),
        )
    }

    private fun terminalCompletionEvents(root: JsonObject, incomplete: Boolean): List<ChatEvent> {
        val holder = root["response"] as? JsonObject ?: root
        val output = holder["output"] as? JsonArray
        if (output != null) {
            for (element in output) {
                val item = element as? JsonObject ?: continue
                if (item.jsonStringOrNull("type") != "function_call") continue
                val call = resolveCall(
                    itemId = item.jsonStringOrNull("id")?.takeIf { it.isNotBlank() },
                    callId = item.jsonStringOrNull("call_id")?.takeIf { it.isNotBlank() },
                )
                item.jsonStringOrNull("name")?.takeIf { it.isNotBlank() }?.let { call.name = it }
                // A completed function_call item carries the authoritative argument string.
                item.jsonStringOrNull("arguments")?.let { call.finalArguments = it }
                sawValidData = true
            }
        }
        val usage = responsesUsageFrom(holder["usage"]) ?: responsesUsageFrom(root["usage"])
        val events = ArrayList<ChatEvent>(3)
        if (usage != null) {
            events += ChatEvent.UsageUpdated(usage)
        }
        val calls = toolCallEvent()
        calls?.let { events += it }
        events += ChatEvent.Finish(responsesToolSafeFinishReason(
            holder, incompleteEvent = incomplete,
        ))
        sawValidData = true
        return events
    }

    private fun resolveCall(itemId: String?, callId: String?): PendingFunctionCall {
        val existing = callId?.let { callsByKey[it] } ?: itemId?.let { callsByKey[it] }
        val call = existing ?: PendingFunctionCall().also { pendingCalls += it }
        if (!itemId.isNullOrBlank()) {
            if (call.itemId == null) call.itemId = itemId
            callsByKey[itemId] = call
        }
        if (!callId.isNullOrBlank()) {
            if (call.callId == null) call.callId = callId
            callsByKey[callId] = call
        }
        return call
    }

    private fun toolCallEvent(): ChatEvent.ToolCall? {
        if (toolCallEmitted) return null
        if (pendingCalls.isEmpty()) return null
        toolCallEmitted = true
        return ChatEvent.ToolCall(pendingCalls.map { it.toWireToolCall() })
    }

    private fun errorFromFailedResponse(root: JsonObject): ChatEvent.Error {
        val holder = root["response"] as? JsonObject
        val nested = holder?.get("error")?.takeUnless { it is JsonNull }
        if (nested != null) {
            errorFromWrappedError(nested)?.let { return it }
        }
        val rootError = root["error"]?.takeUnless { it is JsonNull }
        if (rootError != null) {
            errorFromWrappedError(rootError)?.let { return it }
        }
        if (holder != null &&
            (holder.jsonStringOrNull("message") != null || holder.jsonStringOrNull("code") != null)
        ) {
            errorFromWrappedError(holder)?.let { return it }
        }
        return ChatEvent.Error(
            kind = ChatErrorKind.UNKNOWN,
            detail = "The response failed",
            retryable = false,
        )
    }

    private fun errorFromEventPayload(root: JsonObject, fallbackDetail: String): ChatEvent.Error {
        val nested = root["error"]?.takeUnless { it is JsonNull }
        if (nested != null) {
            errorFromWrappedError(nested)?.let { return it }
        }
        if (root.jsonStringOrNull("message") != null || root.jsonStringOrNull("code") != null) {
            errorFromWrappedError(root)?.let { return it }
        }
        return ChatEvent.Error(
            kind = ChatErrorKind.UNKNOWN,
            detail = fallbackDetail,
            retryable = false,
        )
    }

    private fun errorFromWrappedError(errorElement: JsonElement): ChatEvent.Error? {
        val wrapped = buildJsonObject { put("error", errorElement) }
        return NetworkErrorMapper.streamErrorFrom(wrapped, secrets)
    }

    private fun emptyResponseError(): ChatEvent.Error = ChatEvent.Error(
        kind = ChatErrorKind.UNKNOWN,
        detail = "The server returned an empty or unreadable response",
        retryable = false,
    )

    private fun refusalError(): ChatEvent.Error = ChatEvent.Error(
        kind = ChatErrorKind.UNKNOWN,
        detail = "The model refused to answer the request",
        retryable = false,
    )
}

/** Usage object of a Responses API response: input/output/total and reasoning token details. */
internal fun responsesUsageFrom(element: JsonElement?): TokenUsage? {
    val usage = element as? JsonObject ?: return null
    fun intOf(name: String): Int? =
        (usage[name] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    val details = usage["output_tokens_details"] as? JsonObject
    val reasoning = (details?.get("reasoning_tokens") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    val inputDetails = usage["input_tokens_details"] as? JsonObject
    val cached = (inputDetails?.get("cached_tokens") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    val input = intOf("input_tokens")
    val output = intOf("output_tokens")
    val total = intOf("total_tokens")
    if (input == null && output == null && total == null && reasoning == null && cached == null) {
        return null
    }
    return TokenUsage(
        promptTokens = input,
        completionTokens = output,
        totalTokens = total,
        reasoningTokens = reasoning,
        cachedTokens = cached,
    )
}

/**
 * Maps a Responses completion status / incomplete reason to the chat finish reason vocabulary:
 * `max_output_tokens` -> `length`, `content_filter` -> `content_filter`, everything else -> `stop`.
 */
internal fun mapResponsesFinishReason(holder: JsonObject): String {
    val incomplete = holder["incomplete_details"] as? JsonObject
    val rawReason = incomplete?.jsonStringOrNull("reason")?.trim()?.takeIf { it.isNotEmpty() }
        ?: holder.jsonStringOrNull("status")?.trim()?.takeIf { it.isNotEmpty() }
    return when (rawReason) {
        "max_output_tokens" -> "length"
        "content_filter" -> "content_filter"
        else -> "stop"
    }
}

/**
 * A provider explicitly reports an incomplete response independently of
 * whether it returned text, reasoning or a tool-call draft.
 */
private fun responsesToolSafeFinishReason(
    holder: JsonObject,
    incompleteEvent: Boolean = false,
): String {
    val reason = mapResponsesFinishReason(holder)
    val status = holder.jsonStringOrNull("status")?.trim()?.takeIf { it.isNotEmpty() }
    val isIncomplete = incompleteEvent || (status != null && status != "completed") ||
        holder["incomplete_details"] is JsonObject
    return if (isIncomplete && reason == "stop") "incomplete" else reason
}

/**
 * Fallback parser for a non-streaming Responses JSON body (server ignored `stream=true` or
 * answered a 2xx non-SSE content type). Text parts and reasoning summaries are surfaced once.
 */
internal object OpenAIResponsesResponseDecoder {
    fun parse(body: String, secrets: List<String>): List<ChatEvent> {
        val root = try {
            Json.parseToJsonElement(body.trim()) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return listOf(
            ChatEvent.Error(
                kind = ChatErrorKind.UNKNOWN,
                detail = "The server returned an unreadable response",
                retryable = false,
            )
        )

        NetworkErrorMapper.streamErrorFrom(root, secrets)?.let { error -> return listOf(error) }

        val output = root["output"] as? JsonArray ?: return listOf(
            ChatEvent.Error(
                kind = ChatErrorKind.UNKNOWN,
                detail = "The server returned an unsupported response",
                retryable = false,
            )
        )

        val events = ArrayList<ChatEvent>(4)
        val toolCalls = ArrayList<WireToolCall>()
        var refused = false
        for (element in output) {
            val item = element as? JsonObject ?: continue
            when (item.jsonStringOrNull("type")) {
                "reasoning" -> {
                    val reasoning = reasoningTextOf(item)
                    if (reasoning.isNotEmpty()) {
                        events += ChatEvent.ReasoningDelta(reasoning)
                    }
                }
                "message" -> {
                    val content = item["content"] as? JsonArray
                    if (content != null) {
                        val text = StringBuilder()
                        for (partElement in content) {
                            val part = partElement as? JsonObject ?: continue
                            when (part.jsonStringOrNull("type")) {
                                "output_text" -> part.jsonStringOrNull("text")?.let { text.append(it) }
                                "refusal" -> refused = true
                                "function_call", "tool_call" -> {
                                    toolCalls += toolCallFromJson(part) ?: return listOf(malformedToolEnvelope())
                                }
                            }
                        }
                        if (text.isNotEmpty()) {
                            events += ChatEvent.TextDelta(text.toString())
                        }
                    }
                    val legacyCalls = item["tool_calls"] as? JsonArray
                    if (legacyCalls != null) {
                        for (callElement in legacyCalls) {
                            val call = callElement as? JsonObject ?: return listOf(malformedToolEnvelope())
                            toolCalls += toolCallFromJson(call) ?: return listOf(malformedToolEnvelope())
                        }
                    }
                }
                "function_call" -> {
                    toolCalls += toolCallFromJson(item) ?: return listOf(malformedToolEnvelope())
                }
            }
        }
        if (refused) {
            return listOf(
                ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The model refused to answer the request",
                    retryable = false,
                )
            )
        }
        responsesUsageFrom(root["usage"])?.let { usage -> events += ChatEvent.UsageUpdated(usage) }
        if (toolCalls.isNotEmpty()) events += ChatEvent.ToolCall(toolCalls)
        events += ChatEvent.Finish(responsesToolSafeFinishReason(root))
        return events
    }

    private fun toolCallFromJson(item: JsonObject): WireToolCall? {
        val function = item["function"] as? JsonObject
        val id = item.jsonStringOrNull("call_id")?.takeIf { it.isNotBlank() }
            ?: item.jsonStringOrNull("id")?.takeIf { it.isNotBlank() }
            ?: item.jsonStringOrNull("item_id")?.takeIf { it.isNotBlank() }
        val name = item.jsonStringOrNull("name")?.takeIf { it.isNotBlank() }
            ?: function?.jsonStringOrNull("name")?.takeIf { it.isNotBlank() }
        val arguments = item.jsonStringOrNull("arguments")
            ?: function?.jsonStringOrNull("arguments")
        if (id == null || name == null) return null
        return WireToolCall(
            id = id,
            name = name,
            arguments = arguments.orEmpty(),
        )
    }

    private fun reasoningTextOf(item: JsonObject): String {
        val text = StringBuilder()
        val summary = item["summary"] as? JsonArray
        if (summary != null) {
            for (element in summary) {
                val part = element as? JsonObject ?: continue
                val type = part.jsonStringOrNull("type")
                if (type == null || type == "summary_text") {
                    part.jsonStringOrNull("text")?.let { text.append(it) }
                }
            }
        }
        val content = item["content"] as? JsonArray
        if (content != null) {
            for (element in content) {
                val part = element as? JsonObject ?: continue
                val type = part.jsonStringOrNull("type")
                if (type == null || type == "reasoning_text") {
                    part.jsonStringOrNull("text")?.let { text.append(it) }
                }
            }
        }
        return text.toString()
    }
}
