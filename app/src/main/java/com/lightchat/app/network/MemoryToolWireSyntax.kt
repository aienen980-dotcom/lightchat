package com.lightchat.app.network

import com.lightchat.app.domain.DreamSuggestionCodec

/** For object-valued tool arguments, check raw keys before a JSON map can
 * collapse duplicates. Plain text and unrelated tools keep their existing path. */
internal fun ChatRequest.hasGuardedToolsOnWire(): Boolean =
    tools.any { it.name == "memory_search" || it.name == "memory_propose" || it.name == "web_search" }

internal fun validToolEnvelope(text: String): Boolean =
    DreamSuggestionCodec.validProviderToolEnvelope(text)

internal fun malformedToolEnvelope(): ChatEvent.Error = ChatEvent.Error(
    ChatErrorKind.INVALID_REQUEST,
    detail = "The model returned a malformed tool response.",
    retryable = false,
)
