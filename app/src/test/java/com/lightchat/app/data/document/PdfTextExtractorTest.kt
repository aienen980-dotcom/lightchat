package com.lightchat.app.data.document

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfTextExtractorTest {

    private fun ascii(value: String): ByteArray = value.toByteArray(StandardCharsets.ISO_8859_1)

    private fun flate(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun streamObject(body: ByteArray, filter: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("1 0 obj\n<< /Length ${body.size}$filter >>\nstream\n"))
        out.write(body)
        out.write(ascii("\nendstream\nendobj\n"))
        return out.toByteArray()
    }

    private fun pdf(vararg objects: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("%PDF-1.4\n"))
        for (obj in objects) out.write(obj)
        out.write(ascii("%%EOF\n"))
        return out.toByteArray()
    }

    private fun extract(bytes: ByteArray): DocumentExtraction =
        DocumentTextExtractor.extract(ByteArrayInputStream(bytes), DocumentKind.PDF)

    private fun failure(bytes: ByteArray): DocumentError =
        (extract(bytes) as DocumentExtraction.Failure).error

    @Test
    fun `extracts plain text from an uncompressed PDF`() {
        val content = ascii("BT /F1 12 Tf 72 720 Td (Hello PDF) Tj ET")
        val result = extract(pdf(streamObject(content)))
        assertTrue(result is DocumentExtraction.Text)
        val text = (result as DocumentExtraction.Text).text
        assertTrue(text.contains("Hello PDF"))
    }

    @Test
    fun `extracts escaped literal and TJ spacing`() {
        val content = ascii("BT [(Hel) -250 (lo) -250 (\\(world\\))] TJ ET")
        val result = extract(pdf(streamObject(content)))
        val text = (result as DocumentExtraction.Text).text
        assertTrue(text.contains("Hel lo (world)"))
    }

    @Test
    fun `decodes Flate content with a two-byte ToUnicode CMap`() {
        val cmap = ascii(
            "/CIDInit /ProcSet findresource begin\n" +
                "begincmap\n" +
                "1 beginbfchar\n" +
                "<4F60> <4F60>\n" +
                "<597D> <597D>\n" +
                "endbfchar\n" +
                "endcmap\n",
        )
        val content = ascii("BT /F1 10 Tf <4F60597D> Tj ET")
        // Content stream comes before the CMap on purpose: all CMaps must be
        // collected before content streams are interpreted.
        val pdf = pdf(
            streamObject(flate(content), " /Filter /FlateDecode"),
            streamObject(flate(cmap), " /Filter /FlateDecode"),
        )
        val result = extract(pdf)
        assertTrue(result is DocumentExtraction.Text)
        assertEquals("你好", (result as DocumentExtraction.Text).text.trim())
    }

    @Test
    fun `supports bfrange mappings`() {
        val cmap = ascii(
            "begincmap\n" +
                "1 beginbfrange\n" +
                "<0041> <0043> <0041>\n" +
                "endbfrange\n" +
                "endcmap\n",
        )
        val content = ascii("BT <004100420043> Tj ET")
        val result = extract(pdf(streamObject(flate(content), " /Filter /FlateDecode"), streamObject(cmap)))
        assertEquals("ABC", (result as DocumentExtraction.Text).text.trim())
    }

    @Test
    fun `detects encrypted PDFs`() {
        val pdf = pdf(
            ascii("1 0 obj\n<< /Filter /Standard >>\nendobj\n"),
            ascii("trailer\n<< /Encrypt 2 0 R >>\n%%EOF\n"),
        )
        assertEquals(DocumentError.ENCRYPTED, failure(pdf))
    }

    @Test
    fun `image-only PDF with no text layer reports no text`() {
        val content = ascii("q 100 0 0 100 0 0 cm /Im0 Do Q")
        assertEquals(DocumentError.SCANNED_NO_TEXT, failure(pdf(streamObject(content))))
    }

    @Test
    fun `non-PDF bytes are corrupt`() {
        assertEquals(DocumentError.CORRUPT, failure(ascii("not a pdf")))
        assertEquals(DocumentError.SCANNED_NO_TEXT, failure(ascii("%PDF-1.7\n")))
    }

    @Test
    fun `PDF with unsupported stream filter reports no extractable text`() {
        val content = ascii("BT (Hidden) Tj ET")
        val result = extract(pdf(streamObject(content, " /Filter /ASCII85Decode")))
        assertEquals(DocumentError.SCANNED_NO_TEXT, (result as DocumentExtraction.Failure).error)
    }
}
