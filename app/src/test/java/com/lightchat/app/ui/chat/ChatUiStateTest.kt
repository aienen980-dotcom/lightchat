package com.lightchat.app.ui.chat

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUiStateTest {

    private fun profile(id: String) = ApiProfile(
        id = id,
        name = "Profile $id",
        baseUrl = "https://example.invalid/v1",
        apiKey = "sk-test",
    )

    @Test fun `default state is an unloaded draft with no model`() {
        val state = ChatUiState()
        assertFalse(state.loaded)
        assertTrue(state.draft)
        assertNull(state.conversation)
        assertFalse(state.hasUsableModel)
        assertTrue(state.noProfiles)
        assertTrue(state.messages.isEmpty())
        assertTrue(state.conversations.isEmpty())
        assertNull(state.notice)
    }

    @Test fun `hasUsableModel requires both a selected profile and model`() {
        assertTrue(ChatUiState(selectedProfileId = "p1", selectedModelId = "m1").hasUsableModel)
        assertFalse(ChatUiState(selectedProfileId = "p1").hasUsableModel)
        assertFalse(ChatUiState(selectedModelId = "m1").hasUsableModel)
    }

    @Test fun `noProfiles follows the profile list`() {
        assertTrue(ChatUiState().noProfiles)
        assertFalse(ChatUiState(profiles = listOf(profile("p1"))).noProfiles)
    }

    @Test fun `draft turns into an open conversation when a conversation is present`() {
        val conversation = Conversation(
            id = "c1",
            title = "Hello",
            createdAt = 1L,
            updatedAt = 2L,
        )
        val state = ChatUiState(conversation = conversation)
        assertFalse(state.draft)
    }

    @Test fun `branch info exposes navigation only when there is more than one sibling`() {
        assertFalse(BranchInfo(1, 1, null, null).hasBranches)
        assertTrue(BranchInfo(1, 2, previousId = "older", nextId = null).hasBranches)
    }

    @Test fun `notice keeps kind message and optional action`() {
        val notice = ChatNotice(
            kind = NoticeKind.ERROR,
            message = "boom",
            action = NoticeAction.OPEN_SETTINGS,
        )
        assertEquals(NoticeKind.ERROR, notice.kind)
        assertEquals("boom", notice.message)
        assertEquals(NoticeAction.OPEN_SETTINGS, notice.action)
        assertNull(ChatNotice(NoticeKind.INFO, "hi").action)
    }

    @Test fun `new chat starts at low reasoning with automatic model budgets`() {
        val state = ChatUiState()
        assertEquals(ThinkingLevel.LOW, state.thinkingLevel)
        assertEquals(1.0, state.generationParams.temperature)
        assertNull(state.generationParams.maxOutputTokens)
        assertNull(state.generationParams.contextLimit)
        assertNull(state.generationParams.topP)
        assertNull(state.generationParams.maxMessages)
    }
}
