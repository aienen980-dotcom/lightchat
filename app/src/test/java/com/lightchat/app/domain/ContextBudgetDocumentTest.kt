package com.lightchat.app.domain

import com.lightchat.app.data.document.DocumentKind
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextBudgetDocumentTest {

    private fun node(
        id: String,
        role: Role,
        content: String,
        attachmentIds: List<String> = emptyList(),
    ): MessageNode = MessageNode(
        id = id,
        conversationId = "conv-1",
        parentId = null,
        role = role,
        content = content,
        status = MessageStatus.COMPLETED,
        createdAt = 0L,
        updatedAt = 0L,
        attachmentIds = attachmentIds,
    )

    private fun user(id: String, content: String, attachmentIds: List<String> = emptyList()): MessageNode =
        node(id, Role.USER, content, attachmentIds)

    private fun assistant(id: String, content: String): MessageNode =
        node(id, Role.ASSISTANT, content)

    private fun doc(
        name: String = "notes.txt",
        kind: DocumentKind = DocumentKind.TXT,
        text: String,
    ): DocumentContent = DocumentContent(name, kind, text)

    @Test
    fun `document text is appended to its user message and counted`() {
        val path = listOf(user("u1", "看看这个", listOf("a1")))
        val documents = mapOf("u1" to listOf(doc(text = "alpha beta gamma")))
        val context = ContextBudget.buildContext(path, documentsByMessageId = documents)

        assertEquals(1, context.messages.size)
        val content = context.messages.single().content
        assertTrue(content.startsWith("看看这个"))
        assertTrue(content.contains("<文档 1 name=\"notes.txt\" format=\"txt\">"))
        assertTrue(content.contains("alpha beta gamma"))
        assertTrue(context.estimatedTokens > ContextBudget.estimateTokens("看看这个"))
    }

    @Test
    fun `document-only user message is eligible`() {
        val path = listOf(user("u1", "", listOf("a1")))
        val documents = mapOf("u1" to listOf(doc(text = "只有文档内容")))
        val context = ContextBudget.buildContext(path, documentsByMessageId = documents)

        assertEquals(listOf("u1"), context.keptMessageIds)
        assertTrue(context.messages.single().content.contains("只有文档内容"))
        assertFalse(context.messages.single().content.startsWith("\n"))
    }

    @Test
    fun `long document is excerpted around query keywords and marked`() {
        val filler = "无关内容".repeat(1500)
        val needle = "火星基地的补给船在第三码头降落，装载了三吨水。"
        val text = filler + "\n\n" + needle + "\n\n" + filler
        val path = listOf(user("u1", "补给船 码头", listOf("a1")))
        val context = ContextBudget.buildContext(
            path,
            documentsByMessageId = mapOf("u1" to listOf(doc(text = text))),
        )

        val content = context.messages.single().content
        assertTrue(content.contains(needle))
        assertTrue(content.contains("已按上下文预算节选"))
        assertTrue(content.length < text.length)
        assertFalse(content.contains(filler + "\n\n" + needle + "\n\n" + filler))
    }

    @Test
    fun `excerpt respects the requested token budget`() {
        val text = (1..400).joinToString("\n\n") { "段落$it 内容" + "长".repeat(20) }
        val excerpt = ContextBudget.excerptDocument(text, 200, listOf("段落200"))
        assertTrue(ContextBudget.estimateTokens(excerpt) <= 200)
        assertTrue(excerpt.contains("段落200"))
        assertTrue(excerpt.length < text.length)
    }

    @Test
    fun `documents share a capped budget and old documents are dropped`() {
        val text = "文".repeat(1000)
        val path = listOf(
            user("u1", "旧消息", listOf("a1")),
            assistant("a1", "收到"),
            user("u2", "新消息", listOf("a2")),
        )
        val documents = mapOf(
            "u1" to listOf(doc(name = "old.txt", text = text)),
            "u2" to listOf(doc(name = "new.txt", text = text)),
        )
        // With 2 documents the share is (350 / 2) = 175, text cap 111 tokens each.
        val context = ContextBudget.buildContext(
            path,
            maxInputTokens = 350,
            documentsByMessageId = documents,
        )

        assertEquals(listOf("u2"), context.keptMessageIds)
        assertEquals(2, context.droppedCount)
        assertTrue(context.messages.single().content.contains("new.txt"))
        assertFalse(context.messages.single().content.contains("old.txt"))
    }

    @Test
    fun `document metadata tracks eligibility and budget without text`() {
        val path = listOf(user("u1", "", listOf("a1")))
        val context = ContextBudget.buildContext(
            path,
            maxInputTokens = 200,
            documentCountByMessageId = mapOf("u1" to 1),
            documentTokenEstimatesByMessageId = mapOf("u1" to listOf(40)),
        )

        assertEquals(listOf("u1"), context.keptMessageIds)
        assertEquals("", context.messages.single().content)
        assertEquals(104, context.estimatedTokens)
    }

    @Test
    fun `tiny budget skips documents instead of exceeding it`() {
        val path = listOf(user("u1", "", listOf("a1")))
        val context = ContextBudget.buildContext(
            path,
            maxInputTokens = 50,
            documentsByMessageId = mapOf("u1" to listOf(doc(text = "正文".repeat(500)))),
        )
        assertTrue(context.messages.isEmpty())
    }
}
