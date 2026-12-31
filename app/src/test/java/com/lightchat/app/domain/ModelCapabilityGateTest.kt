package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.ModelSource
import com.lightchat.app.model.Role
import com.lightchat.app.model.capabilities
import com.lightchat.app.model.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCapabilityGateTest {

    private fun message(
        id: String,
        role: Role,
        attachments: List<String> = emptyList(),
    ) = MessageNode(
        id = id,
        conversationId = "c1",
        parentId = null,
        role = role,
        attachmentIds = attachments,
    )

    @Test
    fun `explicit vision false blocks image contexts`() {
        val capabilities = ModelCapabilities(vision = false)
        assertTrue(ModelCapabilityGate.blocksImageInput(capabilities, hasImages = true))
        assertFalse(ModelCapabilityGate.blocksImageInput(capabilities, hasImages = false))
    }

    @Test
    fun `known true and unknown vision allow image contexts`() {
        assertFalse(ModelCapabilityGate.blocksImageInput(ModelCapabilities(vision = true), hasImages = true))
        assertFalse(ModelCapabilityGate.blocksImageInput(ModelCapabilities(), hasImages = true))
        assertFalse(ModelCapabilityGate.blocksImageInput(null as ModelCapabilities?, hasImages = true))
    }

    @Test
    fun `model overload safely handles malformed capability json`() {
        val malformed = ModelInfo("p", "m", capabilitiesJson = "{oops")
        assertFalse(ModelCapabilityGate.blocksImageInput(malformed, hasImages = true))
        val unsupported = ModelInfo("p", "m", capabilitiesJson = """{"vision":false}""")
        assertTrue(ModelCapabilityGate.blocksImageInput(unsupported, hasImages = true))
    }

    @Test
    fun `path images come only from user messages with attachments`() {
        val textOnly = listOf(
            message("u1", Role.USER),
            message("a1", Role.ASSISTANT, attachments = listOf("img-1")),
            message("u2", Role.USER),
        )
        assertFalse(ModelCapabilityGate.hasImagesInPath(textOnly))

        val withImage = listOf(
            message("u1", Role.USER),
            message("a1", Role.ASSISTANT),
            message("u2", Role.USER, attachments = listOf("img-1")),
        )
        assertTrue(ModelCapabilityGate.hasImagesInPath(withImage))
    }

    @Test
    fun `default image support is checked unless explicitly false`() {
        assertTrue(ModelCapabilityGate.defaultImageSupport(null))
        assertTrue(ModelCapabilityGate.defaultImageSupport(ModelCapabilities()))
        assertTrue(ModelCapabilityGate.defaultImageSupport(ModelCapabilities(vision = true)))
        assertFalse(ModelCapabilityGate.defaultImageSupport(ModelCapabilities(vision = false)))
    }

    @Test
    fun `withVision writes only vision and keeps other fields and source`() {
        val original = ModelInfo(
            profileId = "p",
            modelId = "m",
            displayName = "Model",
            source = ModelSource.REMOTE,
            capabilitiesJson = ModelCapabilities(vision = true, document = true, tools = true).toJson(),
            contextWindow = 128000,
            maxOutputTokens = 4096,
        )

        val updated = ModelCapabilityGate.withVision(original, supported = false)
        val parsed = updated.capabilities()
        assertEquals(false, parsed.vision)
        assertEquals(true, parsed.document)
        assertEquals(true, parsed.tools)
        assertEquals(ModelSource.REMOTE, updated.source)
        assertEquals("Model", updated.displayName)
        assertEquals(128000, updated.contextWindow)
        assertEquals(4096, updated.maxOutputTokens)
        assertEquals("""{"vision":false,"document":true,"tools":true}""", updated.capabilitiesJson)

        val restored = ModelCapabilityGate.withVision(updated, supported = true)
        assertEquals(true, restored.capabilities().vision)
        assertEquals(true, restored.capabilities().document)
    }
}
