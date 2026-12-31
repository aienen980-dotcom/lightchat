package com.lightchat.app.data.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DocumentKindTest {

    @Test
    fun plainTextMimeMapsToTxt() {
        assertEquals(DocumentKind.TXT, DocumentKind.fromMimeType("text/plain"))
        assertEquals(DocumentKind.TXT, DocumentKind.fromMimeType("text/plain; charset=utf-8"))
        assertEquals(DocumentKind.TXT, DocumentKind.fromMimeType("TEXT/PLAIN ; Charset=UTF-8"))
    }

    @Test
    fun markdownMimeMapsToMarkdown() {
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.fromMimeType("text/markdown"))
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.fromMimeType("text/markdown; charset=UTF-8"))
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.fromMimeType("text/x-markdown"))
    }

    @Test
    fun docxMimeMapsToDocx() {
        val mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        assertEquals(DocumentKind.DOCX, DocumentKind.fromMimeType(mime))
        assertEquals(DocumentKind.DOCX, DocumentKind.fromMimeType(mime.uppercase() + "; charset=binary"))
    }

    @Test
    fun pdfMimeMapsToPdf() {
        assertEquals(DocumentKind.PDF, DocumentKind.fromMimeType("application/pdf"))
        assertEquals(DocumentKind.PDF, DocumentKind.fromMimeType(" Application/PDF "))
    }

    @Test
    fun unknownMimeIsRejected() {
        assertNull(DocumentKind.fromMimeType(null))
        assertNull(DocumentKind.fromMimeType(""))
        assertNull(DocumentKind.fromMimeType("   "))
        assertNull(DocumentKind.fromMimeType("application/octet-stream"))
        assertNull(DocumentKind.fromMimeType("text/html"))
    }

    @Test
    fun fileNamesMapByExtension() {
        assertEquals(DocumentKind.TXT, DocumentKind.fromFileName("notes.txt"))
        assertEquals(DocumentKind.TXT, DocumentKind.fromFileName("NOTES.TXT"))
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.fromFileName("README.md"))
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.fromFileName("guide.markdown"))
        assertEquals(DocumentKind.DOCX, DocumentKind.fromFileName("report.docx"))
        assertEquals(DocumentKind.PDF, DocumentKind.fromFileName("scan.PDF"))
        assertEquals(DocumentKind.DOCX, DocumentKind.fromFileName("/tmp/files/Plan.DOCX"))
        assertEquals(DocumentKind.DOCX, DocumentKind.fromFileName("C:\\Users\\me\\Plan.DOCX"))
    }

    @Test
    fun invalidOrUnknownFileNamesAreRejected() {
        assertNull(DocumentKind.fromFileName(null))
        assertNull(DocumentKind.fromFileName(""))
        assertNull(DocumentKind.fromFileName("README"))
        assertNull(DocumentKind.fromFileName("notes.txt.bak"))
        assertNull(DocumentKind.fromFileName("archive.tar.gz"))
        assertNull(DocumentKind.fromFileName("trailing."))
        assertNull(DocumentKind.fromFileName(".txt"))
        assertNull(DocumentKind.fromFileName("document.doc"))
    }
}
