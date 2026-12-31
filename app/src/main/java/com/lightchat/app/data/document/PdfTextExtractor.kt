package com.lightchat.app.data.document

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Best-effort, dependency-free PDF text extraction.
 *
 * It scans PDF streams for FlateDecode content streams and ToUnicode CMaps,
 * then interprets the text-showing operators (`Tj`, `TJ`, `'`, `"`). This
 * covers many text-based PDFs (including two-byte CID text with a ToUnicode
 * map) without pulling a full PDF library into the APK. It is deliberately not
 * a complete PDF implementation: encrypted files, scanned/image-only pages,
 * unsupported filters and identity-encoded CID fonts without ToUnicode cannot
 * be extracted and end as a clear failure.
 */
internal object PdfTextExtractor {
    private const val STREAM_WINDOW = 2048
    private const val PER_STREAM_LIMIT = 8 * 1024 * 1024
    private const val TOTAL_DECOMPRESSED_LIMIT = 16 * 1024 * 1024
    private val WINDOWS_1252: Charset = try {
        Charset.forName("windows-1252")
    } catch (e: Exception) {
        StandardCharsets.ISO_8859_1
    }
    private val CP1252_CHARS: CharArray by lazy {
        val bytes = ByteArray(256) { it.toByte() }
        val text = String(bytes, WINDOWS_1252)
        if (text.length == 256) text.toCharArray() else CharArray(256) { it.toChar() }
    }
    private val ENCRYPT_AT_START = Regex("^/Encrypt\\s*(?:\\d+\\s+\\d+\\s+R|<<)")
    private val BFCHAR_BLOCK = Regex("beginbfchar(.*?)endbfchar", RegexOption.DOT_MATCHES_ALL)
    private val BFRANGE_BLOCK = Regex("beginbfrange(.*?)endbfrange", RegexOption.DOT_MATCHES_ALL)
    private val BFRANGE_ENTRY = Regex(
        "<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*(\\[[^\\]]*\\]|<[0-9A-Fa-f]+>)"
    )
    private val HEX_TOKEN = Regex("<([0-9A-Fa-f]+)>")

    fun extract(bytes: ByteArray, limits: DocumentLimits = DocumentLimits): DocumentExtraction {
        if (indexOfAscii(bytes, "%PDF-", 0) !in 0 until minOf(bytes.size, 1024)) {
            return DocumentExtraction.Failure(DocumentError.CORRUPT)
        }
        var encryptAt = indexOfAscii(bytes, "/Encrypt", 0)
        while (encryptAt >= 0) {
            val end = minOf(bytes.size, encryptAt + 64)
            val candidate = String(bytes, encryptAt, end - encryptAt, StandardCharsets.ISO_8859_1)
            if (ENCRYPT_AT_START.containsMatchIn(candidate)) {
                return DocumentExtraction.Failure(DocumentError.ENCRYPTED)
            }
            encryptAt = indexOfAscii(bytes, "/Encrypt", encryptAt + 1)
        }

        val cmap = PdfCMap()
        val contentStreams = ArrayList<ByteArray>()
        var decompressedTotal = 0L
        var pos = 0
        while (true) {
            val streamAt = indexOfAscii(bytes, "stream", pos)
            if (streamAt < 0) break
            val after = streamAt + 6
            if (streamAt > 0 && bytes[streamAt - 1] == 'd'.code.toByte()) {
                pos = after
                continue
            }
            if (after >= bytes.size || (bytes[after] != '\r'.code.toByte() && bytes[after] != '\n'.code.toByte())) {
                pos = after
                continue
            }
            var dataStart = after
            if (dataStart < bytes.size && bytes[dataStart] == '\r'.code.toByte()) dataStart++
            if (dataStart < bytes.size && bytes[dataStart] == '\n'.code.toByte()) dataStart++
            val endStreamAt = indexOfAscii(bytes, "endstream", dataStart)
            if (endStreamAt < 0) break
            pos = endStreamAt + 9

            val dictStart = maxOf(0, streamAt - STREAM_WINDOW)
            val dict = String(bytes, dictStart, streamAt - dictStart, StandardCharsets.ISO_8859_1)
            if (isSkippableDictionary(dict)) continue

            val raw = bytes.copyOfRange(dataStart, endStreamAt)
            val inflated: ByteArray = when {
                dict.contains("/FlateDecode") -> inflateBounded(
                    raw,
                    PER_STREAM_LIMIT,
                    (TOTAL_DECOMPRESSED_LIMIT - decompressedTotal).coerceAtLeast(0L).toInt(),
                )
                dict.contains("/Filter") -> null
                else -> if (raw.size <= PER_STREAM_LIMIT) raw else null
            } ?: continue
            decompressedTotal += inflated.size
            if (decompressedTotal > TOTAL_DECOMPRESSED_LIMIT) break

            if (containsAscii(inflated, "begincmap")) {
                cmap.merge(parseCMap(inflated))
            } else if (containsAscii(inflated, "BT")) {
                contentStreams.add(inflated)
            }
        }

        val out = StringBuilder()
        val maxChars = limits.MAX_EXTRACTED_CHARS + 1
        for (stream in contentStreams) {
            if (out.length >= maxChars) break
            out.append(ContentParser(stream, cmap, maxChars - out.length).parse())
            if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
        }
        val text = out.toString()
        if (text.isBlank()) {
            return DocumentExtraction.Failure(DocumentError.SCANNED_NO_TEXT)
        }
        // Reuse the same sanitizer/truncation rules as the other extractors.
        return DocumentTextExtractor.resultForExtractedText(text, limits)
    }

    private fun isSkippableDictionary(dict: String): Boolean {
        val compact = dict.replace(Regex("\\s+"), "")
        return compact.contains("/Subtype/Image") ||
            compact.contains("/Type/XRef") ||
            compact.contains("/Type/ObjStm") ||
            compact.contains("/Type/Metadata") ||
            compact.contains("/Type/EmbeddedFile") ||
            compact.contains("/Length1") ||
            compact.contains("/Subtype/Type1C") ||
            compact.contains("/Subtype/CIDFontType0C")
    }

    private fun inflateBounded(data: ByteArray, maxBytes: Int, remainingTotal: Int): ByteArray? {
        if (maxBytes <= 0 || remainingTotal <= 0) return null
        val limit = minOf(maxBytes, remainingTotal)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        try {
            val inflater = Inflater()
            try {
                inflater.setInput(data)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buffer)
                    if (n == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                        break
                    }
                    if (out.size() + n > limit) return null
                    out.write(buffer, 0, n)
                }
            } finally {
                inflater.end()
            }
        } catch (e: DataFormatException) {
            return null
        } catch (e: RuntimeException) {
            return null
        }
        return out.toByteArray()
    }

    private fun parseCMap(bytes: ByteArray): PdfCMap {
        val text = String(bytes, StandardCharsets.ISO_8859_1)
        val cmap = PdfCMap()
        for (block in BFCHAR_BLOCK.findAll(text)) {
            val body = block.groupValues[1]
            val token = Regex("<([0-9A-Fa-f]+)>")
            val all = token.findAll(body).map { it.groupValues[1] }.toList()
            var i = 0
            while (i + 1 < all.size) {
                cmap.put(all[i], decodeUtf16Hex(all[i + 1]))
                i += 2
            }
        }
        for (block in BFRANGE_BLOCK.findAll(text)) {
            val body = block.groupValues[1]
            for (entry in BFRANGE_ENTRY.findAll(body)) {
                val lo = entry.groupValues[1].toIntOrNull(16) ?: continue
                val hi = entry.groupValues[2].toIntOrNull(16) ?: continue
                if (hi < lo || hi - lo > 65535) continue
                val target = entry.groupValues[3]
                if (target.startsWith("[")) {
                    val list = HEX_TOKEN.findAll(target).map { it.groupValues[1] }.toList()
                    var code = lo
                    for (hex in list) {
                        if (code > hi) break
                        cmap.putCode(entry.groupValues[1].length, code, decodeUtf16Hex(hex))
                        code++
                    }
                } else {
                    var current = decodeUtf16Hex(target.removeSurrounding("<", ">"))
                    var code = lo
                    while (code <= hi && code <= 0xFFFF) {
                        cmap.putCode(entry.groupValues[1].length, code, current)
                        current = incrementUnicode(current)
                        code++
                    }
                }
            }
        }
        return cmap
    }

    private fun decodeUtf16Hex(hex: String): String {
        val bytes = hexToBytes(hex)
        if (bytes.isEmpty()) return ""
        return try {
            String(bytes, StandardCharsets.UTF_16BE)
        } catch (e: Exception) {
            ""
        }
    }

    private fun incrementUnicode(value: String): String {
        if (value.isEmpty()) return value
        val chars = value.toCharArray()
        var i = chars.lastIndex
        while (i >= 0) {
            if (chars[i] < '\uFFFF') {
                chars[i] = (chars[i].code + 1).toChar()
                return String(chars)
            }
            chars[i] = '\u0000'
            i--
        }
        return value
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filter { it.isLetterOrDigit() }
        if (clean.isEmpty()) return ByteArray(0)
        val padded = if (clean.length % 2 == 1) clean + "0" else clean
        val out = ByteArray(padded.length / 2)
        for (i in out.indices) {
            val high = Character.digit(padded[i * 2], 16)
            val low = Character.digit(padded[i * 2 + 1], 16)
            if (high < 0 || low < 0) return ByteArray(0)
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private class PdfCMap {
        val oneByte = HashMap<Int, String>()
        val twoByte = HashMap<Int, String>()

        fun put(sourceHex: String, value: String) {
            if (value.isEmpty()) return
            val length = sourceHex.length
            val code = sourceHex.toIntOrNull(16) ?: return
            putCode(length, code, value)
        }

        fun putCode(sourceHexLength: Int, code: Int, value: String) {
            if (value.isEmpty()) return
            when {
                sourceHexLength <= 2 -> oneByte[code and 0xFF] = value
                sourceHexLength <= 4 -> twoByte[code and 0xFFFF] = value
            }
        }

        fun merge(other: PdfCMap) {
            oneByte.putAll(other.oneByte)
            twoByte.putAll(other.twoByte)
        }

        fun decode(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            if (bytes.size >= 2 &&
                bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()
            ) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            }
            if (bytes.size % 2 == 0 && twoByte.isNotEmpty()) {
                val builder = StringBuilder()
                var allMapped = true
                var i = 0
                while (i < bytes.size) {
                    val code = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
                    val mapped = twoByte[code]
                    if (mapped == null) {
                        allMapped = false
                        break
                    }
                    builder.append(mapped)
                    i += 2
                }
                if (allMapped && builder.isNotEmpty()) return builder.toString()
            }
            val builder = StringBuilder(bytes.size)
            for (byte in bytes) {
                val code = byte.toInt() and 0xFF
                val mapped = oneByte[code]
                if (mapped != null) {
                    builder.append(mapped)
                } else if (code < 0x80) {
                    builder.append(code.toChar())
                } else {
                    val c = CP1252_CHARS[code]
                    if (c != '\uFFFD') builder.append(c)
                }
            }
            return builder.toString()
        }
    }

    private class ContentParser(
        private val bytes: ByteArray,
        private val cmap: PdfCMap,
        private val maxChars: Int,
    ) {
        private val out = StringBuilder()
        private val operands = ArrayList<Any>()
        private val arrays = ArrayDeque<MutableList<Any>>()
        private var lastTmX: Double? = null
        private var lastTmY: Double? = null

        fun parse(): String {
            var i = 0
            val n = bytes.size
            while (i < n && out.length < maxChars) {
                val c = bytes[i].toInt() and 0xFF
                when {
                    isWhitespace(c) -> i++
                    c == '%'.code -> {
                        i++
                        while (i < n && bytes[i] != '\n'.code.toByte() && bytes[i] != '\r'.code.toByte()) i++
                    }
                    c == '('.code -> {
                        val (value, next) = readLiteral(i)
                        addOperand(value)
                        i = next
                    }
                    c == '<'.code -> {
                        if (i + 1 < n && bytes[i + 1] == '<'.code.toByte()) {
                            i += 2
                        } else {
                            val (value, next) = readHexString(i)
                            addOperand(value)
                            i = next
                        }
                    }
                    c == '>'.code -> i++
                    c == '['.code -> {
                        arrays.addLast(ArrayList())
                        i++
                    }
                    c == ']'.code -> {
                        val array = arrays.removeLastOrNull()
                        if (array != null) {
                            if (arrays.isNotEmpty()) arrays.last().add(array) else operands.add(array)
                        }
                        i++
                    }
                    c == '/'.code -> {
                        i++
                        val start = i
                        while (i < n && !isDelimiter(bytes[i].toInt() and 0xFF)) i++
                        addOperand(String(bytes, start, i - start, StandardCharsets.ISO_8859_1))
                    }
                    c == '\''.code -> {
                        apply("'")
                        i++
                    }
                    c == '"'.code -> {
                        apply("\"")
                        i++
                    }
                    c in '0'.code..'9'.code || c == '+'.code || c == '-'.code || c == '.'.code -> {
                        val start = i
                        i++
                        while (i < n) {
                            val d = bytes[i].toInt() and 0xFF
                            if (d in '0'.code..'9'.code || d == '.'.code) i++ else break
                        }
                        val number = String(bytes, start, i - start, StandardCharsets.ISO_8859_1).toDoubleOrNull()
                        if (number != null) addOperand(number)
                    }
                    else -> {
                        val start = i
                        while (i < n && !isDelimiter(bytes[i].toInt() and 0xFF)) i++
                        if (i == start) {
                            i++
                        } else {
                            val keyword = String(bytes, start, i - start, StandardCharsets.ISO_8859_1)
                            if (keyword == "BI") {
                                // Inline image data: skip to the EI marker if found.
                                val ei = indexOfAscii(bytes, "EI", i)
                                i = if (ei >= 0) ei + 2 else n
                            } else {
                                apply(keyword)
                            }
                        }
                    }
                }
            }
            return out.toString()
        }

        private fun addOperand(value: Any) {
            if (arrays.isNotEmpty()) arrays.last().add(value) else operands.add(value)
        }

        private fun apply(operator: String) {
            when (operator) {
                "Tj" -> (operands.lastOrNull() as? ByteArray)?.let { appendText(cmap.decode(it)) }
                "TJ" -> (operands.lastOrNull() as? List<*>)?.let { list ->
                    for (item in list) {
                        when (item) {
                            is ByteArray -> appendText(cmap.decode(item))
                            is Number -> if (item.toDouble() <= -180.0) appendSpace()
                        }
                    }
                }
                "'" -> {
                    appendNewline()
                    (operands.lastOrNull() as? ByteArray)?.let { appendText(cmap.decode(it)) }
                }
                "\"" -> {
                    appendNewline()
                    (operands.lastOrNull() as? ByteArray)?.let { appendText(cmap.decode(it)) }
                }
                "Td", "TD" -> {
                    val numbers = operands.filterIsInstance<Number>()
                    if (numbers.size >= 2) {
                        val tx = numbers[numbers.size - 2].toDouble()
                        val ty = numbers[numbers.size - 1].toDouble()
                        if (kotlin.math.abs(ty) > 1.0) appendNewline() else if (tx > 1.5) appendSpace()
                    }
                }
                "T*" -> appendNewline()
                "Tm" -> {
                    val numbers = operands.filterIsInstance<Number>()
                    if (numbers.size >= 6) {
                        val x = numbers[numbers.size - 2].toDouble()
                        val y = numbers[numbers.size - 1].toDouble()
                        val lastX = lastTmX
                        val lastY = lastTmY
                        if (lastY != null && kotlin.math.abs(y - lastY) > 1.0) {
                            appendNewline()
                        } else if (lastX != null && x - lastX > 2.0) {
                            appendSpace()
                        }
                        lastTmX = x
                        lastTmY = y
                    }
                }
                "ET" -> if (out.isNotEmpty() && out[out.length - 1] != '\n' && out[out.length - 1] != ' ') {
                    appendNewline()
                }
            }
            operands.clear()
        }

        private fun appendText(value: String) {
            if (value.isEmpty() || out.length >= maxChars) return
            for (ch in value) {
                if (out.length >= maxChars) break
                if (ch == '\u0000') continue
                out.append(ch)
            }
        }

        private fun appendNewline() {
            if (out.isNotEmpty() && out[out.length - 1] != '\n' && out.length < maxChars) out.append('\n')
        }

        private fun appendSpace() {
            if (out.isNotEmpty() && !out[out.length - 1].isWhitespace() && out.length < maxChars) out.append(' ')
        }

        private fun readLiteral(start: Int): Pair<ByteArray, Int> {
            val buffer = ByteArrayOutputStream()
            var i = start + 1
            var depth = 1
            val n = bytes.size
            while (i < n) {
                val c = bytes[i++].toInt() and 0xFF
                when {
                    c == '\\'.code && i < n -> {
                        val escaped = bytes[i++].toInt() and 0xFF
                        when (escaped) {
                            'n'.code -> buffer.write('\n'.code)
                            'r'.code -> buffer.write('\r'.code)
                            't'.code -> buffer.write('\t'.code)
                            'b'.code -> buffer.write(8)
                            'f'.code -> buffer.write(12)
                            '('.code -> buffer.write('('.code)
                            ')'.code -> buffer.write(')'.code)
                            '\\'.code -> buffer.write('\\'.code)
                            '\r'.code -> {
                                if (i < n && bytes[i] == '\n'.code.toByte()) i++
                            }
                            '\n'.code -> Unit
                            in '0'.code..'7'.code -> {
                                var value = escaped - '0'.code
                                var count = 1
                                while (count < 3 && i < n) {
                                    val d = bytes[i].toInt() and 0xFF
                                    if (d in '0'.code..'7'.code) {
                                        value = value * 8 + (d - '0'.code)
                                        i++
                                        count++
                                    } else {
                                        break
                                    }
                                }
                                buffer.write(value and 0xFF)
                            }
                            else -> buffer.write(escaped)
                        }
                    }
                    c == '('.code -> {
                        depth++
                        buffer.write(c)
                    }
                    c == ')'.code -> {
                        depth--
                        if (depth == 0) break
                        buffer.write(c)
                    }
                    else -> buffer.write(c)
                }
            }
            return buffer.toByteArray() to i
        }

        private fun readHexString(start: Int): Pair<ByteArray, Int> {
            val hex = StringBuilder()
            var i = start + 1
            val n = bytes.size
            while (i < n) {
                val c = bytes[i++].toInt() and 0xFF
                if (c == '>'.code) break
                if (!isWhitespace(c)) hex.append(c.toChar())
            }
            return hexToBytes(hex.toString()) to i
        }
    }

    private fun isWhitespace(c: Int): Boolean =
        c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32

    private fun isDelimiter(c: Int): Boolean =
        isWhitespace(c) || c == '('.code || c == ')'.code || c == '<'.code ||
            c == '>'.code || c == '['.code || c == ']'.code || c == '{'.code ||
            c == '}'.code || c == '/'.code || c == '%'.code

    private fun indexOfAscii(bytes: ByteArray, needle: String, start: Int): Int {
        if (needle.isEmpty()) return start
        val first = needle[0].code.toByte()
        val last = bytes.size - needle.length
        var i = maxOf(0, start)
        while (i <= last) {
            if (bytes[i] == first) {
                var matched = true
                var j = 1
                while (j < needle.length) {
                    if (bytes[i + j] != needle[j].code.toByte()) {
                        matched = false
                        break
                    }
                    j++
                }
                if (matched) return i
            }
            i++
        }
        return -1
    }

    private fun containsAscii(bytes: ByteArray, needle: String): Boolean =
        indexOfAscii(bytes, needle, 0) >= 0
}
