package com.lightchat.app.domain

import com.lightchat.app.model.Attachment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentContextMetricsTest {

    private fun row(
        id: String,
        messageId: String,
        mimeType: String,
        path: String,
        sizeBytes: Long = 100L,
    ) = Attachment(
        id = id,
        conversationId = "c1",
        messageId = messageId,
        displayName = "file",
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        localPath = path,
        createdAt = 1L,
    )

    @Test fun `from separates images and documents and sizes documents from disk`() {
        val file = File.createTempFile("attachment-metrics", ".doctext")
        try {
            file.writeBytes(ByteArray(900) { 'a'.code.toByte() })
            val rows = listOf(
                row("img", "u1", "image/jpeg", "/nonexistent/image.jpg"),
                row("doc", "u1", "text/plain", file.absolutePath),
                row("missing-doc", "u2", "application/pdf", "/nonexistent/d.docx"),
            )
            val metrics = AttachmentContextMetrics.from(rows)
            assertEquals(setOf("u1", "u2"), metrics.attachmentMessageIds)
            assertEquals(mapOf("u1" to 1), metrics.imageCountByMessageId)
            assertEquals(mapOf("u1" to 1), metrics.documentCountByMessageId)
            assertEquals(mapOf("u1" to listOf(300)), metrics.documentTokenEstimatesByMessageId)
            assertTrue("u2" in metrics.attachmentMessageIds)
            assertFalse("u2" in metrics.imageCountByMessageId)
            assertFalse("u2" in metrics.documentCountByMessageId)
        } finally {
            file.delete()
        }
    }

    @Test fun `merge combines per-message counts and document estimates`() {
        val first = AttachmentContextMetrics(
            attachmentMessageIds = setOf("u1"),
            imageCountByMessageId = mapOf("u1" to 1),
            documentCountByMessageId = mapOf("u1" to 1),
            documentTokenEstimatesByMessageId = mapOf("u1" to listOf(100)),
        )
        val second = AttachmentContextMetrics(
            attachmentMessageIds = setOf("u1", "u2"),
            imageCountByMessageId = mapOf("u1" to 2, "u2" to 1),
            documentCountByMessageId = mapOf("u1" to 1),
            documentTokenEstimatesByMessageId = mapOf("u1" to listOf(200)),
        )
        val merged = first.merge(second)
        assertEquals(setOf("u1", "u2"), merged.attachmentMessageIds)
        assertEquals(mapOf("u1" to 3, "u2" to 1), merged.imageCountByMessageId)
        assertEquals(mapOf("u1" to 2), merged.documentCountByMessageId)
        assertEquals(mapOf("u1" to listOf(100, 200)), merged.documentTokenEstimatesByMessageId)
        assertEquals(first, first.merge(AttachmentContextMetrics.Empty))
        assertEquals(first, AttachmentContextMetrics.Empty.merge(first))
    }
}
