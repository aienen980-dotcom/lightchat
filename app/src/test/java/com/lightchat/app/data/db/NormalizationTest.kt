package com.lightchat.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NormalizationTest {

    @Test
    fun `optional ids are trimmed and blank becomes null`() {
        assertNull(Normalization.optionalId(null))
        assertNull(Normalization.optionalId(""))
        assertNull(Normalization.optionalId("  "))
        assertNull(Normalization.optionalId("\t\n"))
        assertEquals("abc", Normalization.optionalId(" abc "))
        assertEquals("a b", Normalization.optionalId("  a b\t"))
    }

    @Test
    fun `model ids are trimmed and blank becomes null`() {
        assertNull(Normalization.modelId(null))
        assertNull(Normalization.modelId(""))
        assertNull(Normalization.modelId("   "))
        assertEquals("gpt-4o", Normalization.modelId("  gpt-4o  "))
    }

    @Test
    fun `display names keep their text but blank becomes null`() {
        assertNull(Normalization.displayName(null))
        assertNull(Normalization.displayName(""))
        assertNull(Normalization.displayName("  "))
        assertEquals(" My Model ", Normalization.displayName(" My Model "))
        assertEquals("GPT-4o", Normalization.displayName("GPT-4o"))
    }

    @Test
    fun `conversation timestamp never goes backwards relative to the message`() {
        assertEquals(100L, ConversationTimestamps.afterMessageWrite(now = 100L, messageUpdatedAt = 0L))
        assertEquals(100L, ConversationTimestamps.afterMessageWrite(now = 100L, messageUpdatedAt = 50L))
        assertEquals(500L, ConversationTimestamps.afterMessageWrite(now = 100L, messageUpdatedAt = 500L))
        assertEquals(200L, ConversationTimestamps.afterMessageWrite(now = 200L, messageUpdatedAt = 200L))
        assertEquals(7L, ConversationTimestamps.afterMessageWrite(now = 5L, messageUpdatedAt = 7L))
    }
}
