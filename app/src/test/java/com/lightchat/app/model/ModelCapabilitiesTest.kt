package com.lightchat.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelCapabilitiesTest {

    @Test
    fun `parses known fields and ignores unknown ones`() {
        val json = """{"vision":true,"document":false,"reasoning":true,"search":false,"tools":true,"streaming":true,"embedding":false,"audio":true}"""
        assertEquals(
            ModelCapabilities(
                vision = true,
                document = false,
                reasoning = true,
                search = false,
                tools = true,
                streaming = true,
                embedding = false,
            ),
            ModelInfo("p", "m", capabilitiesJson = json).capabilities(),
        )
    }

    @Test
    fun `absent capability stays unknown on partial json`() {
        val capabilities = ModelInfo("p", "m", capabilitiesJson = """{"vision":false}""").capabilities()
        assertEquals(ModelCapabilities(vision = false), capabilities)
        assertNull(capabilities.document)
        assertNull(capabilities.tools)
    }

    @Test
    fun `missing or blank json yields all unknown`() {
        assertEquals(ModelCapabilities(), ModelInfo("p", "m").capabilities())
        assertEquals(ModelCapabilities(), ModelInfo("p", "m", capabilitiesJson = "   ").capabilities())
    }

    @Test
    fun `malformed or wrongly typed json safely falls back to unknown`() {
        val badValues = listOf(
            "{not json",
            "[]",
            """{"vision":"yes"}""",
            """{"vision":1}""",
            """{"tools":{}}""",
            "null",
        )
        badValues.forEach { raw ->
            assertEquals("input=$raw", ModelCapabilities(), ModelInfo("p", "m", capabilitiesJson = raw).capabilities())
        }
    }

    @Test
    fun `all-unknown capabilities serialize to null`() {
        assertNull(ModelCapabilities().toJson())
    }

    @Test
    fun `serialization omits unknown fields and round trips`() {
        val original = ModelCapabilities(vision = false, tools = true, streaming = false)
        val encoded = original.toJson()
        assertEquals("""{"vision":false,"tools":true,"streaming":false}""", encoded)
        assertEquals(original, ModelInfo("p", "m", capabilitiesJson = encoded).capabilities())
    }

    @Test
    fun `provider input only and total metadata round trip without changing capabilities`() {
        val original = ModelCapabilities(
            vision = false, providerInputTokenLimit = 32_000, providerTotalContextTokenLimit = 40_000,
        )
        val restored = ModelInfo("p", "m", capabilitiesJson = original.toJson()).capabilities()
        assertEquals(original, restored)
        assertNull(ModelInfo("p", "old", capabilitiesJson = """{"tools":true}""").capabilities().providerInputTokenLimit)
    }

    @Test
    fun `toJson preserves explicit false values`() {
        assertEquals("""{"vision":false}""", ModelCapabilities(vision = false).toJson())
    }
}
