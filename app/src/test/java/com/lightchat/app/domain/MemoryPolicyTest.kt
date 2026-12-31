package com.lightchat.app.domain

import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryPolicyTest {

    private fun draft(
        content: String = "用户在做一个名为 LightChat 的 Android 聊天客户端项目。",
        scope: MemoryScope = MemoryScope.GLOBAL,
        scopeId: String = "",
        importance: Int = 3,
        confidence: Double = 0.8,
    ) = MemoryItem(
        id = "m1",
        scope = scope,
        scopeId = scopeId,
        content = content,
        importance = importance,
        confidence = confidence,
    )

    @Test
    fun `validateDraft accepts a normal memory`() {
        assertNull(MemoryPolicy.validateDraft(MemoryScope.GLOBAL, "", "准备发布 v0.4，重点做记忆梳理", 3, 0.8))
        assertNull(MemoryPolicy.validateDraft(MemoryScope.CONVERSATION, "conv-1", "用户偏好简洁回答", 5, 1.0))
    }

    @Test
    fun `validateDraft rejects empty long and invalid fields`() {
        assertEquals(
            MemoryValidationError.EMPTY,
            MemoryPolicy.validateDraft(MemoryScope.GLOBAL, "", "  \n ", 3, 0.8),
        )
        assertEquals(
            MemoryValidationError.TOO_LONG,
            MemoryPolicy.validateDraft(MemoryScope.GLOBAL, "", "字".repeat(MemoryPolicy.MAX_CONTENT_CHARS + 1), 3, 0.8),
        )
        assertEquals(
            MemoryValidationError.SCOPE_ID_REQUIRED,
            MemoryPolicy.validateDraft(MemoryScope.CONVERSATION, "  ", "用户偏好简洁回答", 3, 0.8),
        )
        assertEquals(
            MemoryValidationError.SCOPE_ID_TOO_LONG,
            MemoryPolicy.validateDraft(
                MemoryScope.ASSISTANT,
                "a".repeat(MemoryPolicy.MAX_SCOPE_ID_CHARS + 1),
                "用户偏好简洁回答", 3, 0.8,
            ),
        )
        assertEquals(
            MemoryValidationError.IMPORTANCE_OUT_OF_RANGE,
            MemoryPolicy.validateDraft(MemoryScope.GLOBAL, "", "用户偏好简洁回答", 6, 0.8),
        )
        assertEquals(
            MemoryValidationError.CONFIDENCE_OUT_OF_RANGE,
            MemoryPolicy.validateDraft(MemoryScope.GLOBAL, "", "用户偏好简洁回答", 3, 1.5),
        )
        assertEquals(
            MemoryValidationError.CONFIDENCE_OUT_OF_RANGE,
            MemoryPolicy.validateDraft(MemoryScope.GLOBAL, "", "用户偏好简洁回答", 3, Double.NaN),
        )
    }

    @Test
    fun `normalizeScopeId forces global to empty and trims others`() {
        assertEquals("", MemoryPolicy.normalizeScopeId(MemoryScope.GLOBAL, "anything"))
        assertEquals("conv-1", MemoryPolicy.normalizeScopeId(MemoryScope.CONVERSATION, " conv-1 "))
        assertNull(MemoryPolicy.normalizeScopeId(MemoryScope.CONVERSATION, "  "))
    }

    @Test
    fun `credentials are detected and never validated as memories`() {
        val credentials = listOf(
            "我的 key 是 sk-1234567890abcdef1234567890",
            "api_key: abcd1234",
            "密码：hunter2",
            "card 4111 1111 1111 1111",
            "Bearer abcdefghijklmnop",
            "-----BEGIN PRIVATE KEY-----",
            "ghp_abcdefghijklmnopqrstuvwxyz0123456789",
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop",
        )
        credentials.forEach { text ->
            assertTrue("expected credential detection: $text", MemoryPolicy.containsCredential(text))
            assertEquals(
                MemoryValidationError.CREDENTIAL,
                MemoryPolicy.validateDraft(MemoryScope.GLOBAL, "", text, 3, 0.8),
            )
            assertFalse(MemoryPolicy.canAutoSave(text))
        }
        assertFalse(MemoryPolicy.containsCredential("今天讨论了 API 设计：保持接口稳定。"))
        assertTrue(MemoryPolicy.canAutoSave("今天讨论了 API 设计：保持接口稳定。"))
    }

    @Test
    fun `normalize content and hash are stable across whitespace and case`() {
        val a = "  Rust   Ownership \r\n Basics  "
        val b = "rust ownership basics"
        assertEquals("Rust   Ownership \n Basics", MemoryPolicy.normalizeContent(a))
        assertEquals(MemoryPolicy.normalizeForSearch(a), MemoryPolicy.normalizeForSearch(b))
        assertEquals(MemoryPolicy.contentHash(a), MemoryPolicy.contentHash(b))
        assertNotEquals(MemoryPolicy.contentHash(a), MemoryPolicy.contentHash("Rust ownership"))
    }

    @Test
    fun `sanitize trims fields and cleans sources`() {
        val clean = MemoryPolicy.sanitize(
            draft(content = "  用户偏好简洁回答。\n", scope = MemoryScope.CONVERSATION, scopeId = " conv-1 ").copy(
                sources = listOf(
                    MemorySource(" conv-1 ", " msg-1 "),
                    MemorySource("conv-1", "msg-1"),
                    MemorySource("  ", "msg-2"),
                    MemorySource("conv-2", " "),
                ),
            ),
        )
        assertNotNull(clean)
        assertEquals("用户偏好简洁回答。", clean!!.content)
        assertEquals("conv-1", clean.scopeId)
        assertEquals(
            listOf(MemorySource("conv-1", "msg-1"), MemorySource("conv-2", null)),
            clean.sources,
        )
    }

    @Test
    fun `sanitize returns null for invalid memory`() {
        assertNull(MemoryPolicy.sanitize(draft(content = "密码：hunter2")))
        assertNull(MemoryPolicy.sanitize(draft(importance = 0)))
    }
}
