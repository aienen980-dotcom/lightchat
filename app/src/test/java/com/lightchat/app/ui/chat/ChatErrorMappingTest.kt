package com.lightchat.app.ui.chat

import com.lightchat.app.R
import com.lightchat.app.network.ChatErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatErrorMappingTest {

    @Test fun `every error kind maps to its localized chat string resource`() {
        val expected: Map<ChatErrorKind, Int> = mapOf(
            ChatErrorKind.AUTH to R.string.chat_error_auth,
            ChatErrorKind.FORBIDDEN to R.string.chat_error_forbidden,
            ChatErrorKind.NOT_FOUND to R.string.chat_error_not_found,
            ChatErrorKind.RATE_LIMIT to R.string.chat_error_rate_limit,
            ChatErrorKind.SERVER to R.string.chat_error_server,
            ChatErrorKind.TIMEOUT to R.string.chat_error_timeout,
            ChatErrorKind.NETWORK to R.string.chat_error_network,
            ChatErrorKind.INVALID_REQUEST to R.string.chat_error_invalid_request,
            ChatErrorKind.CONTEXT_LENGTH to R.string.chat_error_context_length,
            ChatErrorKind.UNSUPPORTED_PROTOCOL to R.string.chat_error_unsupported_protocol,
            ChatErrorKind.UNKNOWN to R.string.chat_error_unknown,
        )
        assertEquals("the mapping must cover every enum value", ChatErrorKind.values().toSet(), expected.keys)
        for ((kind, res) in expected) {
            assertEquals("mapping for $kind", res, ChatErrorResources.messageRes(kind))
        }
    }

    @Test fun `each error kind gets a distinct resource`() {
        val resources: List<Int> = ChatErrorKind.values().map { ChatErrorResources.messageRes(it) }
        assertEquals(ChatErrorKind.values().size, resources.toSet().size)
    }

    @Test fun `all mapped ids are real chat error strings`() {
        val ids = ChatErrorKind.values().map { ChatErrorResources.messageRes(it) }
        assertTrue(ids.all { it != 0 })
    }

    @Test fun `detail length is bounded`() {
        assertEquals(400, ChatErrorResources.MAX_DETAIL_LENGTH)
    }
}
