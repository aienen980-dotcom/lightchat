package com.lightchat.app.data.document

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainTextExtractorTest {

    private fun extract(bytes: ByteArray, kind: DocumentKind = DocumentKind.TXT): DocumentExtraction =
        DocumentTextExtractor.extract(ByteArrayInputStream(bytes), kind)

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
    fun utf8BomIsStripped() {
        val payload = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "你好, LightChat".toByteArray(StandardCharsets.UTF_8)
        assertText("你好, LightChat", extract(payload))
    }

    @Test
    fun utf16LittleEndianBomIsDecoded() {
        val payload = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "Hello\n世界".toByteArray(StandardCharsets.UTF_16LE)
        assertText("Hello\n世界", extract(payload))
    }

    @Test
    fun utf16BigEndianBomIsDecoded() {
        val payload = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
            "Hello\n世界".toByteArray(StandardCharsets.UTF_16BE)
        assertText("Hello\n世界", extract(payload))
    }

    @Test
    fun utf8WithoutBomIsDecodedAndInvalidBytesAreReplaced() {
        val bytes = "ok ".toByteArray(StandardCharsets.UTF_8) +
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            " end".toByteArray(StandardCharsets.UTF_8)
        val result = extract(bytes)
        assertTrue(result is DocumentExtraction.Text)
        result as DocumentExtraction.Text
        assertTrue(result.text.startsWith("ok "))
        assertTrue(result.text.contains('\uFFFD'))
        assertTrue(result.text.endsWith(" end"))
        assertFalse(result.truncated)
    }

    @Test
    fun lineEndingsAreNormalized() {
        assertText("a\nb\nc\n", extract("a\r\nb\rc\n".toByteArray(StandardCharsets.UTF_8)))
    }

    @Test
    fun controlCharactersAreRemovedButTabsAndNewlinesRemain() {
        val input = "a\u0000b\u0001c\u0007d\u001Fe\u007Ff\u0085g\u000Bh\tI\nJ"
        assertText("abcdefgh\tI\nJ", extract(input.toByteArray(StandardCharsets.UTF_8)))
    }

    @Test
    fun textLongerThanLimitIsTruncated() {
        val input = "a".repeat(DocumentLimits.MAX_EXTRACTED_CHARS) + "TAIL"
        val result = extract(input.toByteArray(StandardCharsets.UTF_8))
        assertText("a".repeat(DocumentLimits.MAX_EXTRACTED_CHARS), result, truncated = true)
    }

    @Test
    fun textAtLimitIsNotTruncated() {
        val input = "b".repeat(DocumentLimits.MAX_EXTRACTED_CHARS)
        assertText(input, extract(input.toByteArray(StandardCharsets.UTF_8)), truncated = false)
    }

    @Test
    fun emptyAndWhitespaceOnlyInputsAreEmpty() {
        assertFailure(DocumentError.EMPTY, extract(ByteArray(0)))
        assertFailure(DocumentError.EMPTY, extract(" \t\r\n  ".toByteArray(StandardCharsets.UTF_8)))
        assertFailure(DocumentError.EMPTY, extract(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())))
        assertFailure(DocumentError.EMPTY, extract(byteArrayOf(0, 0, 0, 1, 2)))
    }

    @Test
    fun markdownUsesTheSamePlainTextPipeline() {
        assertText(
            "# Title\n\nBody",
            extract("# Title\r\n\r\nBody".toByteArray(StandardCharsets.UTF_8), DocumentKind.MARKDOWN),
        )
    }

    @Test
    fun pdfHeaderWithoutAnyTextReportsNoText() {
        assertFailure(
            DocumentError.SCANNED_NO_TEXT,
            extract("%PDF-1.7".toByteArray(StandardCharsets.UTF_8), DocumentKind.PDF),
        )
    }

    @Test
    fun ioFailureReturnsIoFailure() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("boom")
        }
        assertEquals(
            DocumentExtraction.Failure(DocumentError.IO_FAILURE),
            DocumentTextExtractor.extract(failing, DocumentKind.TXT),
        )
    }

    @Test
    fun callerStreamIsNotClosed() {
        var closed = false
        val stream = object : ByteArrayInputStream("hello".toByteArray(StandardCharsets.UTF_8)) {
            override fun close() {
                closed = true
            }
        }
        DocumentTextExtractor.extract(stream, DocumentKind.TXT)
        assertFalse("extractor must leave the input stream to the caller", closed)
    }

    @Test
    fun inputOverByteLimitReturnsTooLarge() {
        val stream = object : InputStream() {
            private var remaining = DocumentLimits.MAX_INPUT_BYTES + 1

            override fun read(): Int {
                if (remaining <= 0) return -1
                remaining--
                return 'a'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val count = minOf(len, remaining)
                java.util.Arrays.fill(b, off, off + count, 'a'.code.toByte())
                remaining -= count
                return count
            }
        }
        assertEquals(
            DocumentExtraction.Failure(DocumentError.TOO_LARGE),
            DocumentTextExtractor.extract(stream, DocumentKind.TXT),
        )
    }
}
