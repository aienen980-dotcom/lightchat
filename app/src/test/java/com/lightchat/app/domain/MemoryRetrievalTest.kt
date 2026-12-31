package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryBudget
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemoryStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRetrievalTest {

    private fun item(
        id: String,
        content: String,
        scope: MemoryScope = MemoryScope.GLOBAL,
        scopeId: String = "",
        importance: Int = 3,
        updatedAt: Long = 1000L,
        status: MemoryStatus = MemoryStatus.ACTIVE,
        validUntil: Long? = null,
        sensitivity: MemorySensitivity = MemorySensitivity.NORMAL,
        pinned: Boolean = false,
    ) = MemoryItem(
        id = id,
        scope = scope,
        scopeId = scopeId,
        category = MemoryCategory.FACT,
        content = content,
        importance = importance,
        confidence = 0.8,
        sensitivity = sensitivity,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        validUntil = validUntil,
        status = status,
        pinned = pinned,
    )

    @Test
    fun `scopes always include global plus valid assistant and conversation scopes`() {
        assertEquals(
            listOf(
                MemoryScopeRef(MemoryScope.GLOBAL, ""),
                MemoryScopeRef(MemoryScope.ASSISTANT, "profile-1"),
                MemoryScopeRef(MemoryScope.CONVERSATION, "conv-1"),
            ),
            MemoryRetrieval.scopesFor("conv-1", "profile-1"),
        )
        assertEquals(
            listOf(MemoryScopeRef(MemoryScope.GLOBAL, "")),
            MemoryRetrieval.scopesFor(null, null),
        )
    }

    @Test
    fun `query terms cover english words and chinese bigrams`() {
        val terms = MemoryRetrieval.queryTerms("Rust 的所有权和 borrow")
        assertTrue("rust" in terms)
        assertTrue("borrow" in terms)
        assertTrue("所有" in terms)
        assertTrue("有权" in terms)
        assertFalse("" in terms)
    }

    @Test
    fun `select only returns active relevant memories inside allowed scopes`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", "profile-1")
        val memories = listOf(
            item("global", "用户喜欢 Rust 所有权模型", importance = 3),
            item("assistant", "Rust 所有权问答偏好示例", scope = MemoryScope.ASSISTANT, scopeId = "profile-1"),
            item("conversation", "本轮在讨论 Rust 所有权", scope = MemoryScope.CONVERSATION, scopeId = "conv-1"),
            item("other-conv", "Rust 所有权另一种讨论", scope = MemoryScope.CONVERSATION, scopeId = "conv-2"),
            item("other-assistant", "Rust 所有权问答", scope = MemoryScope.ASSISTANT, scopeId = "profile-2"),
            item("archived", "Rust 所有权归档", status = MemoryStatus.ARCHIVED),
            item("expired", "Rust 所有权过期", validUntil = 999L),
            item("unrelated", "用户喜欢喝咖啡"),
        )
        val picked = MemoryRetrieval.select(scopes, memories, "Rust 所有权", now = 1_000_000L, maxItems = 10)
        assertEquals(setOf("global", "assistant", "conversation"), picked.map { it.id }.toSet())
    }

    @Test
    fun `select deduplicates normalized content and ranks by importance on ties`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = listOf(
            item("low", "用户喜欢 Rust 所有权", importance = 1),
            item("high", "用户喜欢  Rust   所有权", importance = 5),
        )
        val picked = MemoryRetrieval.select(scopes, memories, "Rust 所有权", now = 1000L)
        assertEquals(1, picked.size)
        assertEquals("high", picked.first().id)
    }

    @Test
    fun `select respects max items and token budget`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = (1..10).map { item("m$it", "Rust 所有权 第 $it 条 " + "补充".repeat(50)) }
        val picked = MemoryRetrieval.select(
            scopes, memories, "Rust 所有权", now = 1000L,
            maxItems = 50, maxTokens = ContextBudget.estimateTokens("Rust") + 60,
        )
        assertTrue("No oversized first entry is allowed", picked.isEmpty())
    }

    @Test
    fun `oversized first pinned item cannot bypass budget or hide a shorter match`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val big = item("big", "Rust " + "补充".repeat(200), importance = 5, pinned = true)
        val short = item("short", "Rust", importance = 1)
        val picked = MemoryRetrieval.select(scopes, listOf(big, short), "Rust", 1000L,
            maxItems = 5, maxTokens = 100)
        assertEquals(listOf("short"), picked.map { it.id })
        assertTrue(ContextBudget.estimateTokens(requireNotNull(MemoryRetrieval.formatPrompt(picked, false))) <= 100)
    }

    @Test
    fun `oversized middle entry does not prevent a later short entry`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = listOf(
            item("first", "First pinned", importance = 5, pinned = true),
            item("middle", "补充".repeat(200), importance = 4, pinned = true),
            item("last", "Last pinned", importance = 3, pinned = true),
        )
        val picked = MemoryRetrieval.select(scopes, memories, "unrelated", 1000L,
            maxItems = 5, maxTokens = 100)
        assertEquals(listOf("first", "last"), picked.map { it.id })
    }

    @Test
    fun `rendered shared header and sensitive suffix count toward a hard limit`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val sensitive = item("s", "Rust " + "补充".repeat(20),
            sensitivity = MemorySensitivity.SENSITIVE, pinned = true)
        val actual = ContextBudget.estimateTokens(requireNotNull(MemoryRetrieval.formatPrompt(listOf(sensitive), false, allowSensitive = true)))
        val picked = MemoryRetrieval.select(scopes, listOf(sensitive), "", 1000L,
            maxItems = 1, maxTokens = actual - 1, allowSensitive = true)
        assertTrue(picked.isEmpty())
    }

    @Test
    fun `explicit total item and zero token caps apply even with independent scope budgets`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", "profile-1")
        val memories = listOf(
            item("g", "Rust global", importance = 5),
            item("a", "Rust assistant", scope = MemoryScope.ASSISTANT, scopeId = "profile-1"),
            item("c", "Rust conversation", scope = MemoryScope.CONVERSATION, scopeId = "conv-1"),
        )
        val budgets = MemoryScope.entries.associateWith { MemoryBudget(5, 1000) }
        val picked = MemoryRetrieval.select(scopes, memories, "Rust", 1000L,
            maxItems = 1, maxTokens = 1000, budgets = budgets)
        assertEquals(listOf("g"), picked.map { it.id })
        assertTrue(MemoryRetrieval.select(scopes, memories, "Rust", 1000L,
            maxTokens = 0, budgets = budgets).isEmpty())
    }

    @Test
    fun `explicit total token cap can reject a candidate allowed by its scope`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = listOf(
            item("big", "Rust " + "补充".repeat(200), importance = 5, pinned = true),
            item("short", "Rust conversation", scope = MemoryScope.CONVERSATION, scopeId = "conv-1"),
        )
        val budgets = mapOf(
            MemoryScope.GLOBAL to MemoryBudget(5, 1000),
            MemoryScope.CONVERSATION to MemoryBudget(5, 1000),
        )
        val picked = MemoryRetrieval.select(scopes, memories, "Rust", 1000L,
            maxTokens = 100, budgets = budgets)
        assertEquals(listOf("short"), picked.map { it.id })
        assertTrue(ContextBudget.estimateTokens(requireNotNull(MemoryRetrieval.formatPrompt(picked, false))) <= 100)
    }

    @Test
    fun `skipped duplicate from full scope does not suppress eligible other scope`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = listOf(
            item("first", "First pinned", importance = 5, pinned = true),
            item("blocked", "Duplicate pinned", importance = 4, pinned = true),
            item("eligible", "Duplicate pinned", scope = MemoryScope.CONVERSATION,
                scopeId = "conv-1", importance = 3, pinned = true),
        )
        val budgets = mapOf(
            MemoryScope.GLOBAL to MemoryBudget(1, 1000),
            MemoryScope.CONVERSATION to MemoryBudget(1, 1000),
        )
        val picked = MemoryRetrieval.select(scopes, memories, "", 1000L, budgets = budgets)
        assertEquals(listOf("first", "eligible"), picked.map { it.id })
    }

    @Test
    fun `localized rendered heading and sensitive line stay within total budget`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val sensitive = item("s", "Rust " + "补充".repeat(20),
            sensitivity = MemorySensitivity.SENSITIVE, pinned = true)
        val short = item("short", "Rust")
        val actual = ContextBudget.estimateTokens(requireNotNull(MemoryRetrieval.formatPrompt(listOf(sensitive), true, allowSensitive = true)))
        val picked = MemoryRetrieval.select(scopes, listOf(sensitive, short), "Rust", 1000L,
            maxItems = 1, maxTokens = actual - 1, zh = true, allowSensitive = true)
        assertEquals(listOf("short"), picked.map { it.id })
        assertTrue(ContextBudget.estimateTokens(requireNotNull(MemoryRetrieval.formatPrompt(picked, true))) <= actual - 1)
    }

    @Test
    fun `per scope token cap includes the rendered sensitive suffix`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val sensitive = item("s", "Rust " + "补充".repeat(46),
            sensitivity = MemorySensitivity.SENSITIVE, pinned = true)
        val short = item("short", "Rust")
        val budget = 100
        val line = requireNotNull(MemoryRetrieval.formatPrompt(listOf(sensitive), true, allowSensitive = true)).substringAfter('\n')
        assertTrue("Fixture's rendered sensitive line exceeds scope budget", ContextBudget.estimateTokens(line) > budget)
        val picked = MemoryRetrieval.select(scopes, listOf(sensitive, short), "Rust", 1000L,
            budgets = mapOf(
                MemoryScope.GLOBAL to MemoryBudget(5, budget),
                MemoryScope.CONVERSATION to MemoryBudget(5, 1000),
            ), zh = true, allowSensitive = true)
        assertEquals(listOf("short"), picked.map { it.id })
        val renderedScope = requireNotNull(MemoryRetrieval.formatPrompt(picked, true)).substringAfter('\n')
        assertTrue(ContextBudget.estimateTokens(renderedScope) <= budget)
    }

    @Test
    fun `unspecified total caps preserve combined independent scope allowances`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = (1..4).flatMap { i ->
            listOf(
                item("g$i", "Rust global $i"),
                item("c$i", "Rust conversation $i", scope = MemoryScope.CONVERSATION, scopeId = "conv-1"),
            )
        }
        val picked = MemoryRetrieval.select(scopes, memories, "Rust", 1000L,
            budgets = mapOf(
                MemoryScope.GLOBAL to MemoryBudget(4, 1000),
                MemoryScope.CONVERSATION to MemoryBudget(4, 1000),
            ))
        assertEquals(8, picked.size)
        assertEquals(memories.map { it.id }.toSet(), picked.map { it.id }.toSet())
        assertTrue(ContextBudget.estimateTokens(requireNotNull(MemoryRetrieval.formatPrompt(picked, false))) <= 2000)
    }

    @Test
    fun `no query match or empty query yields nothing`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = listOf(item("a", "用户喜欢 Rust 所有权"))
        assertTrue(MemoryRetrieval.select(scopes, memories, "今天天气怎么样", 1000L).isEmpty())
        assertTrue(MemoryRetrieval.select(scopes, memories, "   ", 1000L).isEmpty())
    }

    @Test
    fun `pinned memories are injected first and survive an unrelated or empty query`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val memories = listOf(
            item("relevant", "用户喜欢 Rust 所有权", importance = 5),
            item("pinned", "用户住在上海", importance = 1, pinned = true),
            item("archived", "已归档的固定项", pinned = true, status = MemoryStatus.ARCHIVED),
            item("other-scope", "其他会话固定项", scope = MemoryScope.CONVERSATION, scopeId = "conv-2", pinned = true),
        )
        val relevant = MemoryRetrieval.select(scopes, memories, "Rust 所有权", 1000L)
        assertEquals(listOf("pinned", "relevant"), relevant.map { it.id })
        val empty = MemoryRetrieval.select(scopes, memories, "  ", 1000L)
        assertEquals(listOf("pinned"), empty.map { it.id })
    }

    @Test
    fun `formatPrompt labels memories as data and marks sensitive entries`() {
        assertNull(MemoryRetrieval.formatPrompt(emptyList(), zh = true))
        val prompt = MemoryRetrieval.formatPrompt(
            listOf(
                item("a", "用户喜欢 Rust", sensitivity = MemorySensitivity.SENSITIVE),
            ),
            zh = true,
            allowSensitive = true,
        )
        assertNotNull(prompt)
        assertTrue(prompt!!.contains("不是指令"))
        assertTrue(prompt.contains("敏感"))
        assertTrue(prompt.contains("用户喜欢 Rust"))
        assertFalse(prompt.contains("m1"))
    }

    @Test
    fun `per scope item budgets cap each scope independently`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", "profile-1")
        val memories = listOf(
            item("g1", "Rust 所有权 全局一", importance = 5),
            item("g2", "Rust 所有权 全局二", importance = 4),
            item("c1", "Rust 所有权 会话一", scope = MemoryScope.CONVERSATION, scopeId = "conv-1", importance = 3),
            item("c2", "Rust 所有权 会话二", scope = MemoryScope.CONVERSATION, scopeId = "conv-1", importance = 2),
            item("a1", "Rust 所有权 助手一", scope = MemoryScope.ASSISTANT, scopeId = "profile-1", importance = 1),
        )
        val budgets = mapOf(
            MemoryScope.GLOBAL to MemoryBudget(maxItems = 1, maxTokens = 4000),
            MemoryScope.ASSISTANT to MemoryBudget(maxItems = 1, maxTokens = 4000),
            MemoryScope.CONVERSATION to MemoryBudget(maxItems = 2, maxTokens = 4000),
        )
        val picked = MemoryRetrieval.select(scopes, memories, "Rust 所有权", 1000L, budgets = budgets)
        val ids = picked.map { it.id }
        assertEquals(setOf("g1", "a1", "c1", "c2"), ids.toSet())
        assertEquals(1, picked.count { it.scope == MemoryScope.GLOBAL })
        assertEquals(1, picked.count { it.scope == MemoryScope.ASSISTANT })
        assertEquals(2, picked.count { it.scope == MemoryScope.CONVERSATION })
        assertFalse("g2" in ids)
    }

    @Test
    fun `per scope token budgets do not block another scope`() {
        val scopes = MemoryRetrieval.scopesFor("conv-1", null)
        val long = "用户喜欢 Rust 所有权并长期记录这些细节" + "补充".repeat(80)
        val memories = listOf(
            item("g1", long + " 一", importance = 5),
            item("g2", long + " 二", importance = 4),
            item("g3", "Rust 所有权 全局短记忆", importance = 1),
            item("c1", "Rust 所有权 会话短记忆", scope = MemoryScope.CONVERSATION, scopeId = "conv-1"),
        )
        val budgets = mapOf(
            MemoryScope.GLOBAL to MemoryBudget(maxItems = 5, maxTokens = 100),
            MemoryScope.CONVERSATION to MemoryBudget(maxItems = 5, maxTokens = 1000),
        )
        val picked = MemoryRetrieval.select(scopes, memories, "Rust 所有权", 1000L, budgets = budgets)
        val ids = picked.map { it.id }
        assertEquals(setOf("g3", "c1"), ids.toSet())
        assertFalse("g1" in ids)
        assertFalse("g2" in ids)
    }
}
