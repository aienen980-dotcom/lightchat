package com.lightchat.app.network.openai

import com.lightchat.app.network.readBoundedModelJson
import com.lightchat.app.model.ApiProfile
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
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
 * OpenAI-compatible Chat Completions / Models client.
 *
 * Failure contract:
 * - [streamChat] emits [ChatEvent.RequestStarted] once the request is valid and about to be sent,
 *   followed by deltas and exactly one terminal event: a [ChatEvent.Finish] on normal completion
 *   or a single [ChatEvent.Error]. URL/header validation failures never start a request, so they
 *   surface as just one [ChatEvent.Error] instead of throwing.
 * - [listModels] throws a [ModelClientException] (invalid URL is [ChatErrorKind.INVALID_REQUEST]);
 *   [testConnection] catches that and reports a [ConnectionTestResult].
 * - Coroutine cancellation is rethrown, never converted into an error event.
 *
 * Every request uses a derived [OkHttpClient] that shares the connection pool and dispatcher
 * with [baseClient] while applying the profile's timeout. Streaming requests deliberately have
 * no whole-call timeout (only connect/read/write idle timeouts), so a long answer that keeps
 * producing tokens is not cut off at `timeoutSeconds`; [listModels] and [testConnection] keep
 * a whole-call timeout. [baseClient] is never mutated.
 */
internal class OpenAIChatCompletionsClient(
    private val baseClient: OkHttpClient,
) {
    fun streamChat(request: ChatRequest): Flow<ChatEvent> = callbackFlow {
        val delivery = ModelStreamDelivery(this)
        val profile = request.profile
        val secrets = secretsOf(profile)
        val decoder = OpenAIStreamDecoder(secrets)

        val lock = Any()
        var cancelled = false
        var closed = false
        var eventSource: EventSource? = null
        var forwardedAnyEvent = false

        fun isActive(): Boolean = synchronized(lock) { !closed && !cancelled }

        fun finishAll(events: List<ChatEvent>) {
            val first = synchronized(lock) {
                if (closed) return
                closed = true
                true
            }
            if (first) {
                for (event in events) {
                    if (!delivery.send(event)) break
                }
                close()
            }
        }

        fun install(source: EventSource) {
            val cancelNow = synchronized(lock) {
                if (cancelled || closed) {
                    true
                } else {
                    eventSource = source
                    false
                }
            }
            if (cancelNow) source.cancel()
        }

        fun cancelCurrent() {
            // Release a callback blocked on the full flow before cancelling
            // its socket. No buffered normal completion is discarded.
            delivery.stopWaiting()
            val source = synchronized(lock) {
                cancelled = true
                val current = eventSource
                eventSource = null
                current
            }
            source?.cancel()
        }

        val initialAttempt = request.requestTrace?.forAttempt()
        val httpRequest = try {
            buildChatRequest(request, includeUsage = true).also { initialAttempt?.noteSerialized() }
        } catch (failure: Exception) {
            finishAll(listOf(failure.toStartErrorEvent(secrets)))
            awaitClose { }
            return@callbackFlow
        }

        val client = try {
            clientFor(profile, streaming = true)
        } catch (failure: Exception) {
            finishAll(listOf(failure.toStartErrorEvent(secrets)))
            awaitClose { }
            return@callbackFlow
        }

        fun start(httpRequest: Request, allowUsageRetry: Boolean, attempt: com.lightchat.app.network.RequestTrace?) {
            val attemptClient = client.withRequestTrace(attempt)
            val firstChunkSent = java.util.concurrent.atomic.AtomicBoolean(false)
            var responseIdNoted = false
            val listener = object : EventSourceListener() {
                override fun onOpen(eventSource: EventSource, response: Response) {
                    attempt?.noteResponse(response)
                }

                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    if (!isActive()) return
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
                        is StreamStep.Emit -> {
                            for (event in step.events) {
                                if (!isActive()) return
                                synchronized(lock) { forwardedAnyEvent = true }
                                attempt?.noteEvent(event)
                                if (!delivery.send(event)) return
                            }
                        }
                        is StreamStep.Done -> { step.events.forEach { attempt?.noteEvent(it) }; finishAll(step.events) }
                        StreamStep.Ignore -> Unit
                    }
                }

                override fun onClosed(eventSource: EventSource) {
                    if (!isActive()) return
                    finishAll(decoder.eofEvents())
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    if (!isActive()) return
                    if (isModelStreamFrameLimitFailure(t)) {
                        closeModelStreamFailureResponse(response)
                        finishAll(listOf(modelStreamFrameLimitError()))
                        return
                    }
                    // Strict OpenAI-compatible servers may reject stream_options.
                    // Retry once without it only when nothing has been shown yet.
                    val canRetry = allowUsageRetry && synchronized(lock) { !forwardedAnyEvent } &&
                        rejectsStreamUsage(response)
                    if (canRetry) {
                        val retryAttempt = request.requestTrace?.forAttempt(compatibilityRetry = true)
                        val retryRequest = try {
                            buildChatRequest(request, includeUsage = false).also { retryAttempt?.noteSerialized() }
                        } catch (_: Exception) {
                            null
                        }
                        if (retryRequest != null && isActive()) {
                            start(retryRequest, allowUsageRetry = false, attempt = retryAttempt)
                            return
                        }
                    }
                    finishAll(mapSseFailure(t, response, secrets))
                }
            }
            val admission = try {
                dispatchModelIfAllowed(request, httpRequest.url) {
                    // First dispatch only. The compatibility retry goes through this
                    // very same permission, even from an asynchronous SSE callback.
                    if (allowUsageRetry && trySend(ChatEvent.RequestStarted).isFailure) null
                    else {
                        attempt?.noteEnqueue()
                        EventSources.createFactory(attemptClient).newEventSource(httpRequest, listener)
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
                return
            }
            val source = when (admission) {
                is DispatchOutcome.Opened -> admission.value
                DispatchOutcome.Paused -> {
                    finishAll(listOf(ChatEvent.DispatchPaused))
                    return
                }
                DispatchOutcome.MemoryDenied -> {
                    finishAll(listOf(memoryPrivacyDeniedError()))
                    return
                }
                DispatchOutcome.Revoked, DispatchOutcome.NotOpened -> {
                    finishAll(emptyList())
                    return
                }
            }
            install(source)
        }

        start(httpRequest, allowUsageRetry = true, attempt = initialAttempt)
        try {
            awaitClose { cancelCurrent() }
        } finally {
            cancelCurrent()
        }
    }.buffer(MODEL_STREAM_EVENT_BUFFER)

    suspend fun listModels(profile: ApiProfile): List<RemoteModel> {
        val secrets = secretsOf(profile)
        val request = buildModelsRequest(profile)
        val client = clientFor(profile, streaming = false)
        return client.newCall(request).awaitResponse(secrets) { response ->
            parseModelsResponse(response, secrets)
        }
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

    private fun buildChatRequest(request: ChatRequest, includeUsage: Boolean): Request {
        val url = EndpointUrl.resolve(
            request.profile.baseUrl,
            request.profile.allowInsecureHttp,
            EndpointUrl.CHAT_COMPLETIONS_PATH,
        )
        val payload = buildPayload(request, includeUsage)
        return try {
            val builder = Request.Builder()
                .url(url)
                .applyDefaultHeaders(request.profile, accept = "text/event-stream")
            OpenCodeSession.apply(builder, url, request.profile, request.conversationId)
            builder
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

    private fun buildModelsRequest(profile: ApiProfile): Request {
        val url = EndpointUrl.resolve(profile.baseUrl, profile.allowInsecureHttp, EndpointUrl.MODELS_PATH)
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

    internal fun buildPayload(request: ChatRequest, includeUsage: Boolean = true): String {
        val messages = buildJsonArray {
            for (message in request.messages) {
                val role = message.role.trim().lowercase()
                val hasImages = role == "user" && message.images.isNotEmpty()
                when {
                    role == "tool" -> add(
                        buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", message.toolCallId.orEmpty())
                            put("content", message.content)
                        }
                    )
                    role == "assistant" && message.toolCalls.isNotEmpty() -> add(
                        buildJsonObject {
                            put("role", "assistant")
                            put("content", message.content)
                            message.openAiToolReasoning?.takeIf { it.isNotEmpty() }?.let {
                                put("reasoning_content", it)
                            }
                            put(
                                "tool_calls",
                                buildJsonArray {
                                    for (call in message.toolCalls) {
                                        add(
                                            buildJsonObject {
                                                put("id", call.id)
                                                put("type", "function")
                                                put(
                                                    "function",
                                                    buildJsonObject {
                                                        put("name", call.name)
                                                        put("arguments", call.arguments)
                                                    },
                                                )
                                            }
                                        )
                                    }
                                },
                            )
                        }
                    )
                    hasImages -> add(
                        buildJsonObject {
                        put("role", message.role)
                        put(
                            "content",
                            buildJsonArray {
                                if (message.content.isNotBlank()) {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", message.content)
                                        }
                                    )
                                }
                                for (image in message.images) {
                                    add(
                                        buildJsonObject {
                                            put("type", "image_url")
                                            put(
                                                "image_url",
                                                buildJsonObject { put("url", image.toDataUrl()) },
                                            )
                                        }
                                    )
                                }
                            },
                        )
                        }
                    )
                    else -> add(
                        buildJsonObject {
                            put("role", message.role)
                            put("content", message.content)
                        }
                    )
                }
            }
        }
        return buildJsonObject {
            put("model", request.modelId)
            put("messages", messages)
            put("stream", true)
            if (includeUsage) {
                put(
                    "stream_options",
                    buildJsonObject { put("include_usage", true) },
                )
            }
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
            request.maxOutputTokens?.let { maxTokens -> put("max_tokens", maxTokens) }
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
                put("reasoning_effort", effort)
            }
            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in request.tools) {
                            add(
                                buildJsonObject {
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", tool.name)
                                            put("description", tool.description)
                                            put("parameters", tool.parameters)
                                        },
                                    )
                                }
                            )
                        }
                    },
                )
                put("tool_choice", if (request.requireToolCall) "required" else "auto")
            }
        }.toString()
    }

    private fun Request.Builder.applyDefaultHeaders(profile: ApiProfile, accept: String): Request.Builder {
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
            if (apiKey.isNotEmpty() && name.equals("Authorization", ignoreCase = true)) {
                // Auth is set last from apiKey and can never be overridden by custom headers.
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
            // A streaming answer may outlive timeoutSeconds as long as it keeps producing
            // tokens; connect/read/write bound inactivity instead of the whole response.
            // Non-streaming calls still need a bound on the whole exchange.
            .callTimeout(if (streaming) 0L else seconds.toLong(), TimeUnit.SECONDS)
            .apply { if (streaming) addInterceptor(ModelStreamIngressInterceptor) }
            // API endpoints are configured explicitly. Following a redirect could forward
            // auth or custom secret headers to another origin; surface the 3xx as an error.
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

    private fun parseModelsResponse(response: Response, secrets: List<String>): List<RemoteModel> {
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
        return data.mapNotNull { element ->
            val model = element as? JsonObject ?: return@mapNotNull null
            val id = model.jsonStringOrNull("id")?.trim().orEmpty()
            if (id.isEmpty()) return@mapNotNull null
            RemoteModel(
                id = id,
                displayName = model.jsonStringOrNull("display_name")?.trim()?.takeIf { it.isNotEmpty() },
                ownedBy = model.jsonStringOrNull("owned_by")?.trim()?.takeIf { it.isNotEmpty() },
                contextWindow = model.positiveIntField(
                    "context_length",
                    "context_window",
                    "max_context_length",
                    "max_input_tokens",
                ) ?: (model["top_provider"] as? JsonObject)?.positiveIntField("context_length"),
                maxOutputTokens = model.positiveIntField(
                    "max_output_tokens",
                    "max_completion_tokens",
                ) ?: (model["top_provider"] as? JsonObject)
                    ?.positiveIntField("max_completion_tokens", "max_output_tokens"),
                capabilitiesJson = model.openRouterCapabilitiesJson(),
            )
        }
    }

    private fun readErrorBody(response: Response): String? = try {
        response.peekBody(NetworkErrorMapper.MAX_ERROR_BODY_BYTES).use { body -> body.string() }
    } catch (failure: IOException) {
        null
    }

    private fun rejectsStreamUsage(response: Response?): Boolean {
        if (response == null || (response.code != 400 && response.code != 422)) return false
        val body = readErrorBody(response)?.lowercase() ?: return false
        return "stream_options" in body || "include_usage" in body
    }

    private fun mapSseFailure(t: Throwable?, response: Response?, secrets: List<String>): List<ChatEvent> =
        try {
            when {
                response != null && !response.isSuccessful -> {
                    val mapped = NetworkErrorMapper.mapHttp(response.code, readErrorBody(response), secrets)
                    listOf(mapped.toErrorEvent())
                }
                response != null && response.isSuccessful && !isEventStream(response) -> {
                    // okhttp-sse reports a 2xx response with a non-SSE content type here (raw body
                    // still readable). Accept a plain JSON completion as a fallback.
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
            val parsed = OpenAIResponseDecoder.parse(body, secrets)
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
                    continuation.resumeWith(Result.failure<T>(NetworkErrorMapper.mapThrowable(e, secrets)))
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

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_TIMEOUT_SECONDS = 86_400
    }
}
