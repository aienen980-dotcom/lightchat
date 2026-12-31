package com.lightchat.app.data.db

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.ModelSource
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordMappingTest {

    private fun profileRecord(
        ciphertext: String? = "ciphertext",
        protocol: String = ApiProtocol.OPENAI_CHAT_COMPLETIONS.name,
        headersJson: String = """{"X-Title":"LightChat"}""",
        defaultModelId: String? = "  gpt-4o  ",
    ) = ApiProfileRecord(
        id = "profile-1",
        name = "My endpoint",
        protocol = protocol,
        baseUrl = "https://example.test/v1",
        apiKeyCiphertext = ciphertext,
        allowInsecureHttp = true,
        customHeadersJson = headersJson,
        defaultModelId = defaultModelId,
        timeoutSeconds = 90,
        createdAt = 1000L,
        updatedAt = 2000L,
    )

    @Test
    fun `metadata mapping hides the key and reports hasApiKey truthfully`() {
        val profile = RecordMapping.toApiProfile(profileRecord())
        assertEquals("profile-1", profile.id)
        assertEquals("My endpoint", profile.name)
        assertEquals(ApiProtocol.OPENAI_CHAT_COMPLETIONS, profile.protocol)
        assertEquals("https://example.test/v1", profile.baseUrl)
        assertNull(profile.apiKey)
        assertTrue(profile.hasApiKey)
        assertTrue(profile.allowInsecureHttp)
        assertEquals(mapOf("X-Title" to "LightChat"), profile.customHeaders)
        assertEquals("gpt-4o", profile.defaultModelId)
        assertEquals(90, profile.timeoutSeconds)
        assertEquals(1000L, profile.createdAt)
        assertEquals(2000L, profile.updatedAt)
    }

    @Test
    fun `network mapping exposes the decrypted key`() {
        val profile = RecordMapping.toApiProfile(profileRecord(), apiKey = "sk-secret")
        assertEquals("sk-secret", profile.apiKey)
        assertTrue(profile.hasApiKey)
    }

    @Test
    fun `no ciphertext means no key and hasApiKey false`() {
        val missing = RecordMapping.toApiProfile(profileRecord(ciphertext = null))
        assertNull(missing.apiKey)
        assertFalse(missing.hasApiKey)

        val blank = RecordMapping.toApiProfile(profileRecord(ciphertext = "   "), apiKey = "ghost")
        assertNull(blank.apiKey)
        assertFalse(blank.hasApiKey)

        val ghost = RecordMapping.toApiProfile(profileRecord(ciphertext = null), apiKey = "ghost")
        assertNull(ghost.apiKey)
    }

    @Test
    fun `unknown protocol falls back to openai chat completions`() {
        val profile = RecordMapping.toApiProfile(profileRecord(protocol = "SOMETHING_FUTURE"))
        assertEquals(ApiProtocol.OPENAI_CHAT_COMPLETIONS, profile.protocol)
    }

    @Test
    fun `malformed custom headers map to an empty map`() {
        val profile = RecordMapping.toApiProfile(profileRecord(headersJson = "not json"))
        assertTrue(profile.customHeaders.isEmpty())
    }

    @Test
    fun `blank default model id becomes null`() {
        assertNull(RecordMapping.toApiProfile(profileRecord(defaultModelId = "  ")).defaultModelId)
        assertNull(RecordMapping.toApiProfile(profileRecord(defaultModelId = null)).defaultModelId)
    }

    @Test
    fun `profile record building encodes headers and normalises model id`() {
        val profile = ApiProfile(
            id = "ignored",
            name = "Name",
            protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS,
            baseUrl = "https://example.test/v1",
            apiKey = "should-never-be-stored",
            hasApiKey = true,
            allowInsecureHttp = false,
            customHeaders = mapOf("X-B" to "2", "X-A" to "1"),
            defaultModelId = "  model-x  ",
            timeoutSeconds = 45,
            createdAt = 111L,
            updatedAt = 222L,
        )
        val record = RecordMapping.toApiProfileRecord(
            profile = profile,
            id = "profile-9",
            apiKeyCiphertext = "ct",
            createdAt = 1234L,
            updatedAt = 5678L,
        )
        assertEquals("profile-9", record.id)
        assertEquals("OPENAI_CHAT_COMPLETIONS", record.protocol)
        assertEquals("ct", record.apiKeyCiphertext)
        assertEquals("model-x", record.defaultModelId)
        assertEquals("""{"X-A":"1","X-B":"2"}""", record.customHeadersJson)
        assertEquals(1234L, record.createdAt)
        assertEquals(5678L, record.updatedAt)
        assertFalse(record.customHeadersJson.contains("should-never-be-stored"))

        val roundTripped = RecordMapping.toApiProfile(record)
        assertEquals(profile.name, roundTripped.name)
        assertEquals(profile.baseUrl, roundTripped.baseUrl)
        assertEquals(profile.customHeaders, roundTripped.customHeaders)
        assertEquals("model-x", roundTripped.defaultModelId)
        assertNull(roundTripped.apiKey)
        assertTrue(roundTripped.hasApiKey)
    }

    @Test
    fun `blank ciphertext is not persisted`() {
        val profile = ApiProfile(name = "n", baseUrl = "https://x.test")
        val record = RecordMapping.toApiProfileRecord(profile, "id", "   ", 1L, 2L)
        assertNull(record.apiKeyCiphertext)
        assertFalse(RecordMapping.toApiProfile(record).hasApiKey)
    }

    @Test
    fun `model rows map to model info including source`() {
        val record = ModelRecord(
            profileId = "p1",
            modelId = "gpt-4o",
            displayName = "GPT-4o",
            contextWindow = 128000,
            maxOutputTokens = 16384,
            capabilitiesJson = """{"vision":true}""",
            source = ModelSource.REMOTE.name,
            updatedAt = 99L,
        )
        val model = RecordMapping.toModelInfo(record)
        assertEquals("p1", model.profileId)
        assertEquals("gpt-4o", model.modelId)
        assertEquals("GPT-4o", model.displayName)
        assertEquals(ModelSource.REMOTE, model.source)
        assertEquals(128000, model.contextWindow)
        assertEquals(16384, model.maxOutputTokens)
        assertEquals("""{"vision":true}""", model.capabilitiesJson)
    }

    @Test
    fun `unknown model source falls back to manual`() {
        val record = ModelRecord(profileId = "p", modelId = "m", source = "WHATEVER")
        assertEquals(ModelSource.MANUAL, RecordMapping.toModelInfo(record).source)
    }

    @Test
    fun `model record building trims ids and normalises optional fields`() {
        val record = RecordMapping.toModelRecord(
            ModelInfo(
                profileId = "  p1 ",
                modelId = " m1 ",
                displayName = "   ",
                source = ModelSource.REMOTE,
                capabilitiesJson = "  ",
                contextWindow = 10,
                maxOutputTokens = 20,
            ),
            now = 777L,
        )
        assertEquals("p1", record.profileId)
        assertEquals("m1", record.modelId)
        assertNull(record.displayName)
        assertNull(record.capabilitiesJson)
        assertEquals("REMOTE", record.source)
        assertEquals(10, record.contextWindow)
        assertEquals(20, record.maxOutputTokens)
        assertEquals(777L, record.updatedAt)
    }

    @Test
    fun `conversation round trips through its record`() {
        val conversation = Conversation(
            id = "c1",
            title = "Title",
            createdAt = 10L,
            updatedAt = 20L,
            activeLeafId = "m2",
            profileId = "p1",
            modelId = "gpt-4o",
        )
        assertEquals(conversation, RecordMapping.toConversation(RecordMapping.toConversationRecord(conversation)))
    }

    @Test
    fun `message round trips with usage reasoning and error info`() {
        val message = MessageNode(
            id = "m1",
            conversationId = "c1",
            parentId = "m0",
            role = Role.ASSISTANT,
            content = "Hello 世界",
            reasoningContent = "thinking...",
            modelId = "gpt-4o",
            profileId = "p1",
            status = MessageStatus.STREAMING,
            createdAt = 10L,
            updatedAt = 20L,
            usage = TokenUsage(promptTokens = 1, completionTokens = 2, totalTokens = 3, reasoningTokens = 4),
            finishReason = "stop",
            errorInfo = "none",
        )
        val record = RecordMapping.toMessageRecord(message)
        assertEquals("ASSISTANT", record.role)
        assertEquals("STREAMING", record.status)
        assertNotNull(record.usageJson)
        assertTrue(record.usageJson!!.contains("\"promptTokens\":1"))
        assertEquals(message, RecordMapping.toMessageNode(record))
    }

    @Test
    fun `message without usage stores null usage json`() {
        val message = MessageNode(
            id = "m1",
            conversationId = "c1",
            parentId = null,
            role = Role.USER,
            content = "hi",
            status = MessageStatus.COMPLETED,
            createdAt = 1L,
            updatedAt = 2L,
        )
        val record = RecordMapping.toMessageRecord(message)
        assertNull(record.usageJson)
        val mapped = RecordMapping.toMessageNode(record)
        assertNull(mapped.usage)
        assertEquals(message, mapped)
    }

    @Test
    fun `unknown role and status fall back safely`() {
        val record = MessageRecord(
            id = "m1",
            conversationId = "c1",
            role = "TOOL",
            content = "partial",
            status = "SOMETHING_NEW",
            createdAt = 1L,
            updatedAt = 2L,
        )
        val mapped = RecordMapping.toMessageNode(record)
        assertEquals(Role.USER, mapped.role)
        assertEquals(MessageStatus.INTERRUPTED, mapped.status)
    }

    @Test
    fun `malformed usage json in a row becomes null usage`() {
        val record = MessageRecord(
            id = "m1",
            conversationId = "c1",
            role = Role.ASSISTANT.name,
            content = "x",
            status = MessageStatus.COMPLETED.name,
            createdAt = 1L,
            updatedAt = 2L,
            usageJson = "{broken",
        )
        assertNull(RecordMapping.toMessageNode(record).usage)
    }

    @Test
    fun `message attachment ids round trip through the json column`() {
        val message = MessageNode(
            id = "m1",
            conversationId = "c1",
            parentId = null,
            role = Role.USER,
            content = "",
            attachmentIds = listOf("att-1", "att-2"),
        )
        val record = RecordMapping.toMessageRecord(message)
        assertEquals("""["att-1","att-2"]""", record.attachmentIdsJson)
        assertEquals(listOf("att-1", "att-2"), RecordMapping.toMessageNode(record).attachmentIds)
    }

    @Test
    fun `legacy rows without attachment ids map to an empty list`() {
        val record = MessageRecord(
            id = "m1",
            conversationId = "c1",
            role = Role.USER.name,
            content = "hi",
            status = MessageStatus.COMPLETED.name,
            createdAt = 1L,
            updatedAt = 2L,
            attachmentIdsJson = "[]",
        )
        assertEquals(emptyList<String>(), RecordMapping.toMessageNode(record).attachmentIds)
    }

    @Test
    fun `attachment metadata round trips`() {
        val attachment = Attachment(
            id = "att-1",
            conversationId = "c1",
            messageId = "m1",
            displayName = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 12345L,
            localPath = "/data/user/0/com.lightchat.app/files/attachments/att-1.jpg",
            createdAt = 999L,
        )
        val record = RecordMapping.toAttachmentRecord(attachment)
        assertEquals(attachment, RecordMapping.toAttachment(record))
        assertEquals("image/jpeg", record.mimeType)
        assertEquals(12345L, record.sizeBytes)
    }
}
