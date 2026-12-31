package com.lightchat.app.data.document

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocxTextExtractorTest {

    private val xmlHeader = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        |<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""".trimMargin()
    private val xmlFooter = "</w:body></w:document>"

    private fun wrap(body: String): String = xmlHeader + body + xmlFooter

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun docx(xml: String): ByteArray =
        zip("word/document.xml" to xml.toByteArray(StandardCharsets.UTF_8))

    private fun extract(bytes: ByteArray): DocumentExtraction =
        DocumentTextExtractor.extract(ByteArrayInputStream(bytes), DocumentKind.DOCX)

    private fun addRepeatedEntry(zip: ZipOutputStream, name: String, size: Int) {
        zip.putNextEntry(ZipEntry(name))
        val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
        var remaining = size
        while (remaining > 0) {
            val count = minOf(chunk.size, remaining)
            zip.write(chunk, 0, count)
            remaining -= count
        }
        zip.closeEntry()
    }

    private fun assertText(expected: String, actual: DocumentExtraction, truncated: Boolean = false) {
        assertTrue("expected Text but was $actual", actual is DocumentExtraction.Text)
        actual as DocumentExtraction.Text
        assertEquals(expected, actual.text)
        assertEquals(truncated, actual.truncated)
    }

    private fun assertFailure(expected: DocumentError, actual: DocumentExtraction) {
        assertEquals(DocumentExtraction.Failure(expected), actual)
    }

    @Test
    fun paragraphsBecomeLines() {
        val xml = wrap(
            "<w:p><w:r><w:t>Hello</w:t></w:r></w:p>" +
                "<w:p><w:r><w:t>World</w:t></w:r></w:p>",
        )
        assertText("Hello\nWorld\n", extract(docx(xml)))
    }

    @Test
    fun tabsAndBreaksBecomeWhitespace() {
        val body = "<w:p><w:r><w:t>A</w:t><w:tab/><w:t>B</w:t><w:br/><w:t>C</w:t></w:r></w:p>"
        assertText("A\tB\nC\n", extract(docx(wrap(body))))
    }

    @Test
    fun xmlEntitiesAreDecoded() {
        val body = "<w:p><w:r><w:t>5 &lt; 6 &amp; &quot;quoted&quot; &apos;ok&apos; &#65; &#x42; &#x1F600;</w:t></w:r></w:p>"
        assertText("5 < 6 & \"quoted\" 'ok' A B 😀\n", extract(docx(wrap(body))))
    }

    @Test
    fun onlyTextRunsAreExtracted() {
        val body = "<w:p><w:r><w:t>Keep</w:t></w:r><w:r><w:instrText>DROP</w:instrText></w:r></w:p>"
        assertText("Keep\n", extract(docx(wrap(body))))
    }

    @Test
    fun tabStopDefinitionsDoNotBecomeCharacters() {
        val body = "<w:p><w:pPr><w:tabs><w:tab w:val=\"left\" w:pos=\"720\"/></w:tabs></w:pPr>" +
            "<w:r><w:t>A</w:t><w:tab/><w:t>B</w:t></w:r></w:p>"
        assertText("A\tB\n", extract(docx(wrap(body))))
    }

    @Test
    fun missingDocumentXmlIsCorrupt() {
        val bytes = zip("word/styles.xml" to "<w:styles/>".toByteArray(StandardCharsets.UTF_8))
        assertFailure(DocumentError.CORRUPT, extract(bytes))
    }

    @Test
    fun invalidZipIsCorrupt() {
        assertFailure(DocumentError.CORRUPT, extract("not a zip archive".toByteArray(StandardCharsets.UTF_8)))
        assertFailure(DocumentError.CORRUPT, extract(ByteArray(0)))
    }

    @Test
    fun oleEncryptedContainerIsReportedAsEncrypted() {
        val ole = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
            0x00, 0x00, 0x01, 0x02,
        )
        assertFailure(DocumentError.ENCRYPTED, extract(ole))
    }

    @Test
    fun tooManyZipEntriesReturnsTooLarge() {
        val xml = wrap("<w:p><w:r><w:t>Hello</w:t></w:r></w:p>").toByteArray(StandardCharsets.UTF_8)
        val entries = ArrayList<Pair<String, ByteArray>>(DocumentLimits.MAX_ZIP_ENTRIES + 1)
        entries += "word/document.xml" to xml
        repeat(DocumentLimits.MAX_ZIP_ENTRIES) { entries += "word/extra$it.xml" to ByteArray(0) }
        assertFailure(DocumentError.TOO_LARGE, extract(zip(*entries.toTypedArray())))
    }

    @Test
    fun oversizedZipEntryReturnsTooLarge() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write(wrap("<w:p><w:r><w:t>Hello</w:t></w:r></w:p>").toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
            addRepeatedEntry(zip, "word/blob.bin", DocumentLimits.MAX_ZIP_ENTRY_BYTES + 1)
        }
        assertFailure(DocumentError.TOO_LARGE, extract(out.toByteArray()))
    }

    @Test
    fun oversizedTotalUncompressedContentReturnsTooLarge() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write(wrap("<w:p><w:r><w:t>Hello</w:t></w:r></w:p>").toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
            val chunk = 16 * 1024 * 1024
            repeat(4) { addRepeatedEntry(zip, "word/blob$it.bin", chunk) }
        }
        assertFailure(DocumentError.TOO_LARGE, extract(out.toByteArray()))
    }

    @Test
    fun emptyDocumentContentReturnsEmpty() {
        assertFailure(DocumentError.EMPTY, extract(docx(wrap(""))))
        assertFailure(DocumentError.EMPTY, extract(docx(wrap("<w:p><w:r><w:t>   </w:t></w:r></w:p>"))))
    }

    @Test
    fun ioFailureReturnsIoFailure() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("boom")
        }
        assertEquals(
            DocumentExtraction.Failure(DocumentError.IO_FAILURE),
            DocumentTextExtractor.extract(failing, DocumentKind.DOCX),
        )
    }

    @Test
    fun callerStreamIsNotClosed() {
        var closed = false
        val bytes = docx(wrap("<w:p><w:r><w:t>Hello</w:t></w:r></w:p>"))
        val stream = object : ByteArrayInputStream(bytes) {
            override fun close() {
                closed = true
            }
        }
        val result = DocumentTextExtractor.extract(stream, DocumentKind.DOCX)
        assertTrue(result is DocumentExtraction.Text)
        assertFalse("extractor must leave the input stream to the caller", closed)
    }
}
