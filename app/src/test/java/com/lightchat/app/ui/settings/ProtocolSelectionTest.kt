package com.lightchat.app.ui.settings

import com.lightchat.app.model.ApiProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolSelectionTest {

    @Test
    fun optionsFollowImplementedProtocols() {
        assertEquals(ApiProtocol.implementedValues, ProtocolSelection.options)
        assertTrue(ProtocolSelection.options.all { it.implemented })
    }

    @Test
    fun resolveFindsSavedImplementedProtocol() {
        for (protocol in ApiProtocol.implementedValues) {
            assertEquals(protocol, ProtocolSelection.resolve(protocol.name))
        }
    }

    @Test
    fun resolveFallsBackWhenSavedNameIsMissingOrUnknown() {
        val options = listOf(ApiProtocol.OPENAI_CHAT_COMPLETIONS, ApiProtocol.GEMINI_GENERATE_CONTENT)
        assertEquals(ApiProtocol.OPENAI_CHAT_COMPLETIONS, ProtocolSelection.resolve(null, options))
        assertEquals(ApiProtocol.OPENAI_CHAT_COMPLETIONS, ProtocolSelection.resolve("", options))
        assertEquals(ApiProtocol.OPENAI_CHAT_COMPLETIONS, ProtocolSelection.resolve("NOT_A_PROTOCOL", options))
        assertEquals(
            ApiProtocol.OPENAI_CHAT_COMPLETIONS,
            ProtocolSelection.resolve(ApiProtocol.ANTHROPIC_MESSAGES.name, options),
        )
    }

    @Test
    fun resolveFallsBackToOpenAiWhenNoOptions() {
        assertEquals(
            ApiProtocol.OPENAI_CHAT_COMPLETIONS,
            ProtocolSelection.resolve("anything", emptyList()),
        )
    }

    @Test
    fun resolveStoredKeepsOfferedProtocol() {
        val options = listOf(ApiProtocol.GEMINI_GENERATE_CONTENT, ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        assertEquals(
            ApiProtocol.GEMINI_GENERATE_CONTENT,
            ProtocolSelection.resolveStored(ApiProtocol.GEMINI_GENERATE_CONTENT, options),
        )
    }

    @Test
    fun resolveStoredFallsBackWhenStoredProtocolIsUnavailable() {
        val options = listOf(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        assertEquals(
            ApiProtocol.OPENAI_CHAT_COMPLETIONS,
            ProtocolSelection.resolveStored(ApiProtocol.ANTHROPIC_MESSAGES, options),
        )
        assertEquals(
            ApiProtocol.OPENAI_CHAT_COMPLETIONS,
            ProtocolSelection.resolveStored(ApiProtocol.ANTHROPIC_MESSAGES, emptyList()),
        )
    }

    @Test
    fun labelsAndCheckedIndexMatchOptions() {
        val options = listOf(ApiProtocol.OPENAI_CHAT_COMPLETIONS, ApiProtocol.GEMINI_GENERATE_CONTENT)
        assertEquals(
            listOf("OpenAI Chat Completions", "Gemini GenerateContent"),
            ProtocolSelection.labels(options).toList(),
        )
        assertEquals(0, ProtocolSelection.checkedIndex(options, ApiProtocol.OPENAI_CHAT_COMPLETIONS))
        assertEquals(1, ProtocolSelection.checkedIndex(options, ApiProtocol.GEMINI_GENERATE_CONTENT))
        assertEquals(-1, ProtocolSelection.checkedIndex(options, ApiProtocol.ANTHROPIC_MESSAGES))
    }

    @Test
    fun canChooseRequiresMoreThanOneOption() {
        assertFalse(ProtocolSelection.canChoose(emptyList()))
        assertFalse(ProtocolSelection.canChoose(listOf(ApiProtocol.OPENAI_CHAT_COMPLETIONS)))
        assertTrue(
            ProtocolSelection.canChoose(
                listOf(ApiProtocol.OPENAI_CHAT_COMPLETIONS, ApiProtocol.GEMINI_GENERATE_CONTENT),
            ),
        )
    }
}
