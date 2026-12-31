package com.lightchat.app.data.document

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Pure JVM document text extraction. The caller owns [input]; this object never
 * closes it. ZIP entries are scanned by hand because the only supported XML
 * source is `word/document.xml` and no XML parser (or third-party library) is
 * needed, which also avoids XXE.
 */
object DocumentTextExtractor {
    private const val WORD_DOCUMENT_ENTRY = "word/document.xml"
    private const val BUFFER_SIZE = 16 * 1024
    private const val OLE_HEADER_SIZE = 8
    private val OLE_HEADER = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
    )

    fun extract(
        input: InputStream,
        kind: DocumentKind,
        limits: DocumentLimits = DocumentLimits,
    ): DocumentExtraction {
        return try {
            when (kind) {
                DocumentKind.TXT, DocumentKind.MARKDOWN -> extractPlainText(input, limits)
                DocumentKind.DOCX -> extractDocx(input, limits)
                DocumentKind.PDF -> PdfTextExtractor.extract(readAll(input, limits.MAX_INPUT_BYTES), limits)
            }
        } catch (e: LimitExceededException) {
            DocumentExtraction.Failure(DocumentError.TOO_LARGE)
        } catch (e: DocumentCorruptException) {
            DocumentExtraction.Failure(DocumentError.CORRUPT)
        } catch (e: ZipException) {
            DocumentExtraction.Failure(DocumentError.CORRUPT)
        } catch (e: IOException) {
            DocumentExtraction.Failure(DocumentError.IO_FAILURE)
        }
    }

    private fun extractPlainText(input: InputStream, limits: DocumentLimits): DocumentExtraction {
        val bytes = readAll(input, limits.MAX_INPUT_BYTES)
        return toResult(decodeText(bytes), limits)
    }

    private fun readAll(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) {
                val single = input.read()
                if (single < 0) break
                total++
                if (total > maxBytes) throw LimitExceededException()
                out.write(single)
                continue
            }
            total += read
            if (total > maxBytes) throw LimitExceededException()
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * UTF-8 and UTF-16 LE/BE byte-order marks are honored. Without a BOM the
     * bytes are decoded as UTF-8, replacing malformed sequences.
     */
    private fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            }
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun toResult(raw: CharSequence, limits: DocumentLimits): DocumentExtraction {
        val sanitized = sanitize(raw, limits.MAX_EXTRACTED_CHARS)
        if (!sanitized.hasNonWhitespace) return DocumentExtraction.Failure(DocumentError.EMPTY)
        return DocumentExtraction.Text(sanitized.text, sanitized.truncated)
    }

    internal fun resultForExtractedText(raw: CharSequence, limits: DocumentLimits): DocumentExtraction =
        toResult(raw, limits)

    /**
     * Normalizes CRLF/CR to LF, strips NUL and control characters (except tab
     * and line feed), and caps the result at [maxChars], keeping a trailing
     * surrogate pair intact when possible.
     */
    private fun sanitize(raw: CharSequence, maxChars: Int): SanitizedText {
        val out = StringBuilder(minOf(raw.length, maxChars))
        var truncated = false
        var hasNonWhitespace = false
        var i = 0
        while (i < raw.length) {
            var c = raw[i]
            if (c == '\r') {
                if (i + 1 < raw.length && raw[i + 1] == '\n') i++
                c = '\n'
            }
            i++
            if (!isAllowedChar(c)) continue
            if (!c.isWhitespace()) hasNonWhitespace = true
            if (out.length == maxChars && c.isLowSurrogate()) {
                if (out.isNotEmpty() && out[out.length - 1].isHighSurrogate()) {
                    out.setLength(out.length - 1)
                    truncated = true
                    continue
                }
            }
            if (out.length < maxChars) {
                out.append(c)
            } else {
                truncated = true
            }
        }
        return SanitizedText(out.toString(), truncated, hasNonWhitespace)
    }

    private fun isAllowedChar(c: Char): Boolean {
        if (c == '\n' || c == '\t') return true
        val code = c.code
        if (code < 0x20 || code == 0x7F) return false
        return code !in 0x80..0x9F
    }

    private fun extractDocx(input: InputStream, limits: DocumentLimits): DocumentExtraction {
        val bounded = BoundedInputStream(input, limits.MAX_INPUT_BYTES)
        val probe = ByteArray(OLE_HEADER_SIZE)
        val probeCount = readUpTo(bounded, probe)
        if (probeCount == OLE_HEADER_SIZE && startsWithOleHeader(probe)) {
            return DocumentExtraction.Failure(DocumentError.ENCRYPTED)
        }

        val pushback = PushbackInputStream(bounded, OLE_HEADER_SIZE)
        if (probeCount > 0) pushback.unread(probe, 0, probeCount)
        val zip = ZipInputStream(BufferedInputStream(pushback, BUFFER_SIZE), StandardCharsets.UTF_8)
        val buffer = ByteArray(BUFFER_SIZE)
        var entryCount = 0
        var totalUncompressed = 0L
        var documentXml: ByteArray? = null

        while (true) {
            val entry = zip.nextEntry ?: break
            entryCount++
            if (entryCount > limits.MAX_ZIP_ENTRIES) throw LimitExceededException()
            if (entry.size > limits.MAX_ZIP_ENTRY_BYTES) throw LimitExceededException()

            val captureXml = entry.name == WORD_DOCUMENT_ENTRY && documentXml == null
            val xmlOut = if (captureXml) ByteArrayOutputStream() else null
            var entryBytes = 0L
            while (true) {
                val read = zip.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                entryBytes += read
                if (entryBytes > limits.MAX_ZIP_ENTRY_BYTES) throw LimitExceededException()
                totalUncompressed += read
                if (totalUncompressed > limits.MAX_TOTAL_UNCOMPRESSED_BYTES) {
                    throw LimitExceededException()
                }
                xmlOut?.write(buffer, 0, read)
            }
            if (xmlOut != null) {
                documentXml = xmlOut.toByteArray()
            }
        }

        val xmlBytes = documentXml ?: return DocumentExtraction.Failure(DocumentError.CORRUPT)
        return toResult(WordXmlTextScanner.scan(decodeText(xmlBytes)), limits)
    }

    private fun readUpTo(input: InputStream, target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val read = input.read(target, total, target.size - total)
            if (read < 0) break
            if (read == 0) {
                val single = input.read()
                if (single < 0) break
                target[total++] = single.toByte()
                continue
            }
            total += read
        }
        return total
    }

    private fun startsWithOleHeader(bytes: ByteArray): Boolean {
        if (bytes.size < OLE_HEADER.size) return false
        for (i in OLE_HEADER.indices) {
            if (bytes[i] != OLE_HEADER[i]) return false
        }
        return true
    }

    private class BoundedInputStream(
        private val source: InputStream,
        private val maxBytes: Int,
    ) : InputStream() {
        private var bytesRead = 0

        override fun read(): Int {
            val value = source.read()
            if (value >= 0) account(1)
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val read = source.read(b, off, len)
            if (read > 0) account(read)
            return read
        }

        private fun account(count: Int) {
            bytesRead += count
            if (bytesRead > maxBytes) throw LimitExceededException()
        }

        override fun available(): Int = source.available()

        override fun close() {
            // The caller owns the source stream.
        }
    }

    private data class SanitizedText(
        val text: String,
        val truncated: Boolean,
        val hasNonWhitespace: Boolean,
    )

    /**
     * Minimal scanning of WordprocessingML: only `<w:t>` text is collected;
     * `<w:tab/>` becomes a tab, `<w:br/>`/`<w:cr/>` and `</w:p>` become line
     * feeds. Entity handling covers the five XML built-ins and numeric
     * references. It intentionally ignores formatting, tables and numbering.
     */
    private object WordXmlTextScanner {
        fun scan(xml: String): String {
            val out = StringBuilder()
            var inText = false
            var inTabStops = false
            var i = 0
            while (i < xml.length) {
                val c = xml[i]
                if (c != '<') {
                    if (inText) {
                        if (c == '&') {
                            val entityEnd = findEntityEnd(xml, i)
                            if (entityEnd > i) {
                                val decoded = decodeEntity(xml.substring(i + 1, entityEnd))
                                if (decoded != null) {
                                    out.append(decoded)
                                    i = entityEnd + 1
                                    continue
                                }
                            }
                        }
                        out.append(c)
                    }
                    i++
                    continue
                }

                if (xml.startsWith("<!--", i)) {
                    val end = xml.indexOf("-->", i + 4)
                    if (end < 0) throw DocumentCorruptException()
                    i = end + 3
                    continue
                }
                if (xml.startsWith("<![CDATA[", i)) {
                    val end = xml.indexOf("]]>", i + 9)
                    if (end < 0) throw DocumentCorruptException()
                    if (inText) out.append(xml, i + 9, end)
                    i = end + 3
                    continue
                }
                if (xml.startsWith("<?", i)) {
                    val end = xml.indexOf("?>", i + 2)
                    if (end < 0) throw DocumentCorruptException()
                    i = end + 2
                    continue
                }
                if (xml.startsWith("<!", i)) {
                    i = skipDeclaration(xml, i + 2)
                    continue
                }

                val tagEnd = findTagEnd(xml, i + 1)
                if (tagEnd < 0) throw DocumentCorruptException()
                var p = i + 1
                var closing = false
                if (p < tagEnd && xml[p] == '/') {
                    closing = true
                    p++
                }
                val nameStart = p
                while (p < tagEnd && !xml[p].isWhitespace() && xml[p] != '/') p++
                val name = xml.substring(nameStart, p)
                if (name.isEmpty()) throw DocumentCorruptException()
                val selfClosing = !closing && xml[tagEnd - 1] == '/'

                if (closing) {
                    when (name) {
                        "w:t" -> inText = false
                        "w:p" -> out.append('\n')
                        "w:tabs" -> inTabStops = false
                    }
                } else {
                    when (name) {
                        "w:t" -> if (!selfClosing) inText = true
                        "w:tab" -> if (!inTabStops) out.append('\t')
                        "w:br", "w:cr" -> out.append('\n')
                        "w:tabs" -> if (!selfClosing) inTabStops = true
                    }
                }
                i = tagEnd + 1
            }
            return out.toString()
        }

        private fun findEntityEnd(xml: String, start: Int): Int {
            val maxEnd = minOf(xml.length, start + 14)
            var i = start + 1
            while (i < maxEnd) {
                val c = xml[i]
                when {
                    c == ';' -> return if (i > start + 1) i else -1
                    c == '<' || c == '&' || c.isWhitespace() -> return -1
                }
                i++
            }
            return -1
        }

        private fun decodeEntity(entity: String): String? {
            return when (entity) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> decodeNumericEntity(entity)
            }
        }

        private fun decodeNumericEntity(entity: String): String? {
            if (!entity.startsWith("#")) return null
            val code = if (entity.length > 2 && (entity[1] == 'x' || entity[1] == 'X')) {
                entity.substring(2).toIntOrNull(16)
            } else {
                entity.substring(1).toIntOrNull(10)
            } ?: return null
            if (code !in 0..0x10FFFF) return null
            if (code in 0xD800..0xDFFF) return null
            return String(Character.toChars(code))
        }

        private fun findTagEnd(xml: String, start: Int): Int {
            var quote = '\u0000'
            var i = start
            while (i < xml.length) {
                val c = xml[i]
                if (quote != '\u0000') {
                    if (c == quote) quote = '\u0000'
                } else {
                    when (c) {
                        '"', '\'' -> quote = c
                        '>' -> return i
                    }
                }
                i++
            }
            return -1
        }

        private fun skipDeclaration(xml: String, start: Int): Int {
            var quote = '\u0000'
            var bracketDepth = 0
            var i = start
            while (i < xml.length) {
                val c = xml[i]
                if (quote != '\u0000') {
                    if (c == quote) quote = '\u0000'
                } else {
                    when (c) {
                        '"', '\'' -> quote = c
                        '[' -> bracketDepth++
                        ']' -> if (bracketDepth > 0) bracketDepth--
                        '>' -> if (bracketDepth == 0) return i + 1
                    }
                }
                i++
            }
            throw DocumentCorruptException()
        }
    }
}

private class LimitExceededException : RuntimeException()

private class DocumentCorruptException : RuntimeException()
