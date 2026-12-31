package com.lightchat.app.data

import com.lightchat.app.data.document.DocumentError
import com.lightchat.app.data.document.DocumentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentAttachmentPolicyTest {

    @Test
    fun `document kinds expose canonical mime types`() {
        assertEquals("text/plain", DocumentKind.TXT.mimeType)
        assertEquals("text/markdown", DocumentKind.MARKDOWN.mimeType)
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            DocumentKind.DOCX.mimeType,
        )
        assertEquals("application/pdf", DocumentKind.PDF.mimeType)
        assertEquals(DocumentKind.TXT, DocumentKind.fromMimeType("text/plain; charset=utf-8"))
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.fromMimeType("text/x-markdown"))
        assertEquals(DocumentKind.DOCX, DocumentKind.fromMimeType(DocumentKind.DOCX.mimeType))
        assertEquals(DocumentKind.PDF, DocumentKind.fromFileName("REPORT.PDF"))
    }

    @Test
    fun `pdf is recognized and extractable`() {
        assertTrue(DocumentAttachmentPolicy.isExtractable(DocumentKind.PDF))
        assertTrue(DocumentAttachmentPolicy.isExtractable(DocumentKind.TXT))
        assertTrue(DocumentAttachmentPolicy.isExtractable(DocumentKind.MARKDOWN))
        assertTrue(DocumentAttachmentPolicy.isExtractable(DocumentKind.DOCX))
    }

    @Test
    fun `document display names are sanitized with a per-kind fallback`() {
        assertEquals("notes.txt", DocumentAttachmentPolicy.displayNameFrom("notes.txt", DocumentKind.TXT))
        assertEquals("document.md", DocumentAttachmentPolicy.displayNameFrom("  ", DocumentKind.MARKDOWN))
        assertEquals("document.docx", DocumentAttachmentPolicy.displayNameFrom(null, DocumentKind.DOCX))
        assertEquals("document.pdf", DocumentAttachmentPolicy.displayNameFrom(null, DocumentKind.PDF))
        assertEquals(
            "大纲",
            DocumentAttachmentPolicy.displayNameFrom("C:\\docs\\大纲\u0007.txt", DocumentKind.TXT)
                .substringBefore('.'),
        )
        assertEquals(
            "a".repeat(120),
            DocumentAttachmentPolicy.displayNameFrom("a".repeat(200), DocumentKind.TXT),
        )
    }

    @Test
    fun `document extraction failures map to attachment errors`() {
        assertEquals(
            AttachmentError.DOCUMENT_UNSUPPORTED,
            DocumentAttachmentPolicy.attachmentError(DocumentError.UNSUPPORTED_TYPE),
        )
        assertEquals(
            AttachmentError.INPUT_TOO_LARGE,
            DocumentAttachmentPolicy.attachmentError(DocumentError.TOO_LARGE),
        )
        assertEquals(
            AttachmentError.DOCUMENT_EMPTY,
            DocumentAttachmentPolicy.attachmentError(DocumentError.EMPTY),
        )
        assertEquals(
            AttachmentError.DOCUMENT_EMPTY,
            DocumentAttachmentPolicy.attachmentError(DocumentError.SCANNED_NO_TEXT),
        )
        assertEquals(
            AttachmentError.CORRUPT_DOCUMENT,
            DocumentAttachmentPolicy.attachmentError(DocumentError.ENCRYPTED),
        )
        assertEquals(
            AttachmentError.CORRUPT_DOCUMENT,
            DocumentAttachmentPolicy.attachmentError(DocumentError.CORRUPT),
        )
        assertEquals(
            AttachmentError.CORRUPT_DOCUMENT,
            DocumentAttachmentPolicy.attachmentError(DocumentError.IO_FAILURE),
        )
    }

    @Test
    fun `attachment candidates distinguish images from documents`() {
        val image = AttachmentCandidate(AttachmentKind.IMAGE, "image/png", null, "photo.png")
        val document = AttachmentCandidate(
            AttachmentKind.DOCUMENT,
            DocumentKind.DOCX.mimeType,
            DocumentKind.DOCX,
            "notes.docx",
        )
        assertEquals("image/png", image.mimeType)
        assertEquals(DocumentKind.DOCX, document.documentKind)
    }
}
