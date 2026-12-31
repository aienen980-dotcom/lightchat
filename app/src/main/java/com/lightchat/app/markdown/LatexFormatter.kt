package com.lightchat.app.markdown

/**
 * Small, dependency-free TeX-to-Unicode pretty printer used for inline and
 * block math in chat messages.
 *
 * It is deliberately forgiving: unknown commands degrade to their readable
 * name, malformed groups are flattened, recursion and input size are bounded,
 * and no exception ever escapes [format] / [formatInline]. The raw math
 * delimiter wrappers (`\[...\]`, `$$...$$`, `\(...\)`, `$...$`) are stripped
 * even when formatting falls back to the source text.
 */
object LatexFormatter {

    private const val MAX_INPUT_LENGTH = 20_000
    private const val MAX_DEPTH = 32
    private const val MAX_COMMAND_NAME = 40

    /** Formats display math (may contain `\\` line breaks). */
    fun format(raw: String): String = safeFormat(raw, inline = false)

    /** Formats inline math (`\\` and newlines collapse to spaces). */
    fun formatInline(raw: String): String = safeFormat(raw, inline = true)

    /**
     * Removes one pair of outer math delimiters when present. Used as the
     * readable fallback for oversized input and exposed for tests.
     */
    fun stripDelimiters(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) return ""
        if (value.length >= 4 && value.startsWith("$$") && value.endsWith("$$")) {
            return value.substring(2, value.length - 2).trim()
        }
        if (
            value.length >= 4 &&
            value.startsWith("\\[") &&
            value.endsWith("\\]")
        ) {
            return value.substring(2, value.length - 2).trim()
        }
        if (
            value.length >= 4 &&
            value.startsWith("\\(") &&
            value.endsWith("\\)")
        ) {
            return value.substring(2, value.length - 2).trim()
        }
        if (
            value.length >= 2 &&
            value.startsWith("$") &&
            value.endsWith("$") &&
            !value.startsWith("$$")
        ) {
            return value.substring(1, value.length - 1).trim()
        }
        // Malformed/unclosed wrappers: still remove whichever edge delimiter
        // is present so source never leaks raw `\[` / `$$` / `\(`.
        when {
            value.startsWith("$$") -> value = value.substring(2).trim()
            value.startsWith("\\[") -> value = value.substring(2).trim()
            value.startsWith("\\(") -> value = value.substring(2).trim()
            value.startsWith("$") -> value = value.substring(1).trim()
        }
        when {
            value.endsWith("$$") -> value = value.substring(0, value.length - 2).trim()
            value.endsWith("\\]") -> value = value.substring(0, value.length - 2).trim()
            value.endsWith("\\)") -> value = value.substring(0, value.length - 2).trim()
            value.endsWith("$") &&
                !value.endsWith("\\$") -> value = value.substring(0, value.length - 1).trim()
        }
        return value
    }

    private fun safeFormat(raw: String, inline: Boolean): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length > MAX_INPUT_LENGTH) return stripDelimiters(trimmed)
        return try {
            val inner = stripDelimiters(trimmed)
            Translator(inner, inline).translate().trim()
        } catch (_: Exception) {
            stripDelimiters(trimmed)
        }
    }

    private class Translator(
        private val s: String,
        private val inline: Boolean,
        private val startDepth: Int = 0,
    ) {
        private val n = s.length
        private var i = 0

        fun translate(): String = parseRange(depth = startDepth, stopAtBrace = false)

        private fun parseRange(depth: Int, stopAtBrace: Boolean): String {
            val out = StringBuilder()
            while (i < n) {
                val c = s[i]
                when (c) {
                    '}' -> {
                        if (stopAtBrace) {
                            i++
                            return out.toString()
                        }
                        i++ // stray closing brace from malformed input
                    }
                    '{' -> {
                        i++
                        if (depth >= MAX_DEPTH) {
                            appendFlattenedGroup(out, 1)
                        } else {
                            out.append(parseRange(depth + 1, stopAtBrace = true))
                        }
                    }
                    '\\' -> {
                        i++
                        out.append(parseCommand(depth))
                    }
                    '^' -> {
                        i++
                        out.append(toSuperscript(parseScriptArg(depth)))
                    }
                    '_' -> {
                        i++
                        out.append(toSubscript(parseScriptArg(depth)))
                    }
                    '&' -> {
                        out.append(' ')
                        i++
                    }
                    '~' -> {
                        out.append(' ')
                        i++
                    }
                    '\n', '\r' -> {
                        out.append(if (inline) ' ' else c)
                        i++
                    }
                    else -> {
                        out.append(c)
                        i++
                    }
                }
            }
            return out.toString()
        }

        private fun appendFlattenedGroup(out: StringBuilder, initial: Int) {
            var balance = initial
            while (i < n && balance > 0) {
                val c = s[i]
                i++
                when (c) {
                    '{' -> {
                        balance++
                        out.append('{')
                    }
                    '}' -> {
                        balance--
                        if (balance > 0) out.append('}')
                    }
                    '\\' -> {
                        if (i < n) {
                            out.append(s[i])
                            i++
                        } else {
                            out.append('\\')
                        }
                    }
                    '\n' -> out.append(if (inline) ' ' else '\n')
                    else -> out.append(c)
                }
            }
        }

        private fun parseCommand(depth: Int): String {
            if (i >= n) return "\\"
            val c = s[i]
            if (!c.isLetter()) {
                i++
                return when (c) {
                    '\\' -> if (inline) " " else "\n"
                    ',', ';', ':', ' ', '!' -> if (c == '!') "" else " "
                    '{', '}', '%', '$', '#', '&', '_' -> c.toString()
                    '[', ']', '(', ')' -> "" // stray inner delimiter wrappers
                    else -> c.toString()
                }
            }
            val start = i
            var count = 0
            while (i < n && s[i].isLetter() && count < MAX_COMMAND_NAME) {
                i++
                count++
            }
            val name = s.substring(start, i)
            if (i < n && s[i] == '*') i++
            if (depth >= MAX_DEPTH) return name

            when (name) {
                "frac", "dfrac", "tfrac", "cfrac" -> {
                    val numerator = parseArgument(depth)
                    val denominator = parseArgument(depth)
                    return fraction(numerator, denominator)
                }
                "sqrt" -> {
                    val index = parseOptionalBracket(depth)
                    val argument = parseArgument(depth)
                    return squareRoot(index, argument)
                }
                "text", "textrm", "textnormal", "mbox", "mathrm", "mathbf", "mathit",
                "mathsf", "mathtt", "textbf", "textit", "emph", "operatorname",
                -> return parseRawArgument()
                "mathbb" -> return parseRawArgument().map { blackboard(it) }.joinToString("")
                "mathcal", "mathscr", "mathfrak", "boxed" -> return parseRawArgument()
                "left", "right", "big", "Big", "bigg", "Bigg", "bigl", "bigr",
                "Bigl", "Bigr", "biggl", "biggr", "Biggl", "Biggr",
                -> return parseDelimiter()
                "begin", "end" -> {
                    parseRawArgument()
                    return ""
                }
                "overline", "bar" -> return decorate(parseArgument(depth), '\u0305')
                "underline" -> return decorate(parseArgument(depth), '\u0332')
                "hat", "widehat" -> return decorate(parseArgument(depth), '\u0302')
                "tilde", "widetilde" -> return decorate(parseArgument(depth), '\u0303')
                "vec" -> return decorate(parseArgument(depth), '\u20D7')
                "dot" -> return decorate(parseArgument(depth), '\u0307')
                "ddot" -> return decorate(parseArgument(depth), '\u0308')
                "not" -> return "\u00AC"
                "binom", "dbinom", "tbinom" -> {
                    val top = parseArgument(depth)
                    val bottom = parseArgument(depth)
                    return "C($top, $bottom)"
                }
                "overset", "underset" -> {
                    val annotation = parseArgument(depth)
                    val base = parseArgument(depth)
                    return if (annotation.isEmpty()) base else "$base^($annotation)"
                }
                "quad" -> return if (inline) " " else "\u2003"
                "qquad" -> return if (inline) " " else "\u2003\u2003"
                "enspace", "thinspace" -> return " "
                "limits", "nolimits", "displaystyle", "textstyle", "scriptstyle",
                "scriptscriptstyle", "rm", "bf", "it", "sf", "tt",
                -> return ""
            }

            SYMBOLS[name]?.let { return it }
            if (name in FUNCTIONS) return name

            // Unknown command: keep its readable name; a braced argument is
            // rendered as a function call rather than raw TeX.
            val save = i
            skipSpaces()
            return if (i < n && s[i] == '{') {
                val argument = parseArgument(depth)
                if (argument.isEmpty()) name else "$name($argument)"
            } else {
                i = save
                name
            }
        }

        private fun parseArgument(depth: Int): String {
            skipSpaces()
            if (i >= n) return ""
            val c = s[i]
            return when {
                c == '{' -> {
                    i++
                    if (depth >= MAX_DEPTH) {
                        val out = StringBuilder()
                        appendFlattenedGroup(out, 1)
                        out.toString()
                    } else {
                        parseRange(depth + 1, stopAtBrace = true)
                    }
                }
                c == '\\' -> {
                    i++
                    parseCommand(depth + 1)
                }
                else -> {
                    i++
                    c.toString()
                }
            }
        }

        private fun parseScriptArg(depth: Int): String {
            skipSpaces()
            if (i >= n) return ""
            val c = s[i]
            return when {
                c == '{' -> {
                    i++
                    if (depth >= MAX_DEPTH) {
                        val out = StringBuilder()
                        appendFlattenedGroup(out, 1)
                        out.toString()
                    } else {
                        parseRange(depth + 1, stopAtBrace = true)
                    }
                }
                c == '\\' -> {
                    i++
                    parseCommand(depth + 1)
                }
                else -> {
                    i++
                    c.toString()
                }
            }
        }

        private fun parseRawArgument(): String {
            skipSpaces()
            if (i >= n) return ""
            if (s[i] != '{') {
                if (s[i] == '\\') {
                    i++
                    return parseCommand(MAX_DEPTH)
                }
                val ch = s[i]
                i++
                return ch.toString()
            }
            i++ // opening brace
            val out = StringBuilder()
            var balance = 1
            while (i < n && balance > 0) {
                val c = s[i]
                when {
                    c == '\\' && i + 1 < n -> {
                        val next = s[i + 1]
                        when (next) {
                            '{', '}', '%', '$', '#', '&', '_' -> {
                                out.append(next)
                                i += 2
                            }
                            '\\' -> {
                                out.append(if (inline) ' ' else '\n')
                                i += 2
                            }
                            ',', ';', ':', ' ' -> {
                                out.append(' ')
                                i += 2
                            }
                            else -> {
                                out.append(c)
                                i++
                            }
                        }
                    }
                    c == '{' -> {
                        balance++
                        out.append(c)
                        i++
                    }
                    c == '}' -> {
                        balance--
                        if (balance > 0) out.append(c)
                        i++
                    }
                    else -> {
                        out.append(c)
                        i++
                    }
                }
            }
            return out.toString()
        }

        private fun parseOptionalBracket(depth: Int): String {
            val save = i
            skipSpaces()
            if (i >= n || s[i] != '[') {
                i = save
                return ""
            }
            i++
            val start = i
            var nest = 0
            while (i < n) {
                val c = s[i]
                if (c == '\\' && i + 1 < n) {
                    i += 2
                    continue
                }
                if (c == '[') {
                    nest++
                } else if (c == ']') {
                    if (nest == 0) {
                        val raw = s.substring(start, i)
                        i++
                        return formatFragment(raw, depth)
                    }
                    nest--
                }
                i++
            }
            return formatFragment(s.substring(start), depth)
        }

        private fun formatFragment(raw: String, depth: Int): String =
            try {
                Translator(raw.trim(), inline, startDepth = depth + 1).translate().trim()
            } catch (_: Exception) {
                raw.trim()
            }

        private fun parseDelimiter(): String {
            skipSpaces()
            if (i >= n) return ""
            if (s[i] == '\\') {
                i++
                if (i >= n) return ""
                if (s[i].isLetter()) {
                    val start = i
                    var count = 0
                    while (i < n && s[i].isLetter() && count < MAX_COMMAND_NAME) {
                        i++
                        count++
                    }
                    val name = s.substring(start, i)
                    return DELIMITERS[name] ?: SYMBOLS[name] ?: name
                }
                val ch = s[i]
                i++
                return when (ch) {
                    '|' -> "\u2016"
                    '.' -> ""
                    else -> ch.toString()
                }
            }
            val ch = s[i]
            i++
            return if (ch == '.') "" else ch.toString()
        }

        private fun skipSpaces() {
            while (i < n && (s[i] == ' ' || s[i] == '\t' || s[i] == '\r' || s[i] == '\n')) i++
        }
    }

    private fun decorate(value: String, mark: Char): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return ""
        return trimmed + mark
    }

    private fun fraction(numerator: String, denominator: String): String {
        val top = numerator.trim()
        val bottom = denominator.trim()
        if (top.isEmpty()) return bottom
        if (bottom.isEmpty()) return top
        val left = if (isSimpleOperand(top)) top else "($top)"
        val right = if (isSimpleOperand(bottom)) bottom else "($bottom)"
        return "$left/$right"
    }

    private fun squareRoot(index: String, argument: String): String {
        val value = argument.trim()
        val idx = index.trim()
        val body = if (isSimpleOperand(value) || value.isEmpty()) value else "($value)"
        if (idx.isEmpty() || idx == "2") return "\u221A$body"
        if (idx == "3") return "\u221B$body"
        if (idx == "4") return "\u221C$body"
        return "${toSuperscript(idx)}\u221A$body"
    }

    private fun isSimpleOperand(value: String): Boolean {
        if (value.isEmpty() || value.length > 2) return false
        for (ch in value) {
            if (ch.isWhitespace()) return false
            if (ch in "+-\u2212=<>*/,;^_()[]{}") return false
        }
        return true
    }

    private fun blackboard(ch: Char): String = when (ch) {
        'R' -> "\u211D"
        'N' -> "\u2115"
        'Z' -> "\u2124"
        'Q' -> "\u211A"
        'C' -> "\u2102"
        'P' -> "\u2119"
        'H' -> "\u210D"
        else -> ch.toString()
    }

    private fun toSuperscript(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return ""
        val out = StringBuilder(value.length)
        for (ch in value) {
            val mapped = SUPERSCRIPTS[ch]
            if (mapped == null) {
                return if (value.length == 1) "^$value" else "^($value)"
            }
            out.append(mapped)
        }
        return out.toString()
    }

    private fun toSubscript(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return ""
        val out = StringBuilder(value.length)
        for (ch in value) {
            val mapped = SUBSCRIPTS[ch]
            if (mapped == null) {
                return if (value.length == 1) "_$value" else "_($value)"
            }
            out.append(mapped)
        }
        return out.toString()
    }

    private val SUPERSCRIPTS: Map<Char, Char> = mapOf(
        '0' to '\u2070', '1' to '\u00B9', '2' to '\u00B2', '3' to '\u00B3',
        '4' to '\u2074', '5' to '\u2075', '6' to '\u2076', '7' to '\u2077',
        '8' to '\u2078', '9' to '\u2079',
        '+' to '\u207A', '-' to '\u207B', '=' to '\u207C',
        '(' to '\u207D', ')' to '\u207E',
        'a' to '\u1D43', 'b' to '\u1D47', 'c' to '\u1D9C', 'd' to '\u1D48',
        'e' to '\u1D49', 'f' to '\u1DA0', 'g' to '\u1D4D', 'h' to '\u02B0',
        'i' to '\u2071', 'j' to '\u02B2', 'k' to '\u1D4F', 'l' to '\u02E1',
        'm' to '\u1D50', 'n' to '\u207F', 'o' to '\u1D52', 'p' to '\u1D56',
        'r' to '\u02B3', 's' to '\u02E2', 't' to '\u1D57', 'u' to '\u1D58',
        'v' to '\u1D5B', 'w' to '\u02B7', 'x' to '\u02E3', 'y' to '\u02B8',
        'z' to '\u1DBB',
        '\u03B1' to '\u1D45', '\u03B2' to '\u1D5D', '\u03B3' to '\u1D5E',
        '\u03B4' to '\u1D5F', '\u03B8' to '\u1DBF', '\u03C6' to '\u1D60',
        '\u03C7' to '\u1D61',
    )

    private val SUBSCRIPTS: Map<Char, Char> = mapOf(
        '0' to '\u2080', '1' to '\u2081', '2' to '\u2082', '3' to '\u2083',
        '4' to '\u2084', '5' to '\u2085', '6' to '\u2086', '7' to '\u2087',
        '8' to '\u2088', '9' to '\u2089',
        '+' to '\u208A', '-' to '\u208B', '=' to '\u208C',
        '(' to '\u208D', ')' to '\u208E',
        'a' to '\u2090', 'e' to '\u2091', 'h' to '\u2095', 'i' to '\u1D62',
        'j' to '\u2C7C', 'k' to '\u2096', 'l' to '\u2097', 'm' to '\u2098',
        'n' to '\u2099', 'o' to '\u2092', 'p' to '\u209A', 'r' to '\u1D63',
        's' to '\u209B', 't' to '\u209C', 'u' to '\u1D64', 'v' to '\u1D65',
        'x' to '\u2093',
        '\u03B2' to '\u1D66', '\u03B3' to '\u1D67', '\u03C1' to '\u1D68',
        '\u03C6' to '\u1D69', '\u03C7' to '\u1D6A',
    )

    private val DELIMITERS: Map<String, String> = mapOf(
        "langle" to "\u27E8",
        "rangle" to "\u27E9",
        "lvert" to "|",
        "rvert" to "|",
        "lVert" to "\u2016",
        "rVert" to "\u2016",
        "vert" to "|",
        "Vert" to "\u2016",
        "lfloor" to "\u230A",
        "rfloor" to "\u230B",
        "lceil" to "\u2308",
        "rceil" to "\u2309",
        "lbrace" to "{",
        "rbrace" to "}",
    )

    private val FUNCTIONS: Set<String> = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc",
        "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh", "coth",
        "log", "ln", "lg", "exp", "lim", "limsup", "liminf",
        "max", "min", "sup", "inf", "det", "dim", "gcd", "hom", "ker",
        "deg", "arg", "Pr",
    )

    private val SYMBOLS: Map<String, String> = mapOf(
        // Greek lowercase
        "alpha" to "\u03B1", "beta" to "\u03B2", "gamma" to "\u03B3",
        "delta" to "\u03B4", "epsilon" to "\u03B5", "varepsilon" to "\u03B5",
        "zeta" to "\u03B6", "eta" to "\u03B7", "theta" to "\u03B8",
        "vartheta" to "\u03D1", "iota" to "\u03B9", "kappa" to "\u03BA",
        "varkappa" to "\u03F0", "lambda" to "\u03BB", "mu" to "\u03BC",
        "nu" to "\u03BD", "xi" to "\u03BE", "omicron" to "\u03BF",
        "pi" to "\u03C0", "varpi" to "\u03D6", "rho" to "\u03C1",
        "varrho" to "\u03F1", "sigma" to "\u03C3", "varsigma" to "\u03C2",
        "tau" to "\u03C4", "upsilon" to "\u03C5", "phi" to "\u03C6",
        "varphi" to "\u03C6", "chi" to "\u03C7", "psi" to "\u03C8",
        "omega" to "\u03C9",
        // Greek uppercase
        "Alpha" to "\u0391", "Beta" to "\u0392", "Gamma" to "\u0393",
        "Delta" to "\u0394", "Epsilon" to "\u0395", "Zeta" to "\u0396",
        "Eta" to "\u0397", "Theta" to "\u0398", "Iota" to "\u0399",
        "Kappa" to "\u039A", "Lambda" to "\u039B", "Mu" to "\u039C",
        "Nu" to "\u039D", "Xi" to "\u039E", "Omicron" to "\u039F",
        "Pi" to "\u03A0", "Rho" to "\u03A1", "Sigma" to "\u03A3",
        "Tau" to "\u03A4", "Upsilon" to "\u03A5", "Phi" to "\u03A6",
        "Chi" to "\u03A7", "Psi" to "\u03A8", "Omega" to "\u03A9",
        // Operators and relations
        "times" to "\u00D7", "div" to "\u00F7", "cdot" to "\u00B7",
        "ast" to "\u2217", "star" to "\u22C6", "pm" to "\u00B1",
        "mp" to "\u2213", "le" to "\u2264", "leq" to "\u2264",
        "ge" to "\u2265", "geq" to "\u2265", "ne" to "\u2260",
        "neq" to "\u2260", "approx" to "\u2248", "equiv" to "\u2261",
        "sim" to "\u223C", "simeq" to "\u2243", "cong" to "\u2245",
        "propto" to "\u221D", "ll" to "\u226A", "gg" to "\u226B",
        "prec" to "\u227A", "succ" to "\u227B", "subset" to "\u2282",
        "subseteq" to "\u2286", "supset" to "\u2283",
        "supseteq" to "\u2287", "in" to "\u2208", "notin" to "\u2209",
        "ni" to "\u220B", "cup" to "\u222A", "cap" to "\u2229",
        "setminus" to "\u2216", "wedge" to "\u2227", "land" to "\u2227",
        "vee" to "\u2228", "lor" to "\u2228", "oplus" to "\u2295",
        "otimes" to "\u2297", "perp" to "\u22A5", "parallel" to "\u2225",
        "mid" to "|", "vert" to "|", "Vert" to "\u2016",
        "langle" to "\u27E8", "rangle" to "\u27E9",
        "lfloor" to "\u230A", "rfloor" to "\u230B",
        "lceil" to "\u2308", "rceil" to "\u2309",
        "lbrace" to "{", "rbrace" to "}",
        // Big operators and misc symbols
        "sum" to "\u2211", "prod" to "\u220F", "coprod" to "\u2210",
        "int" to "\u222B", "iint" to "\u222C", "iiint" to "\u222D",
        "oint" to "\u222E", "bigcup" to "\u22C3", "bigcap" to "\u22C2",
        "infty" to "\u221E", "partial" to "\u2202", "nabla" to "\u2207",
        "forall" to "\u2200", "exists" to "\u2203", "nexists" to "\u2204",
        "emptyset" to "\u2205", "varnothing" to "\u2205",
        "angle" to "\u2220", "triangle" to "\u25B3", "circ" to "\u2218",
        "degree" to "\u00B0", "prime" to "\u2032", "hbar" to "\u210F",
        "ell" to "\u2113", "Re" to "\u211C", "Im" to "\u2111",
        "aleph" to "\u2135", "top" to "\u22A4", "bot" to "\u22A5",
        "neg" to "\u00AC", "lnot" to "\u00AC",
        // Arrows
        "to" to "\u2192", "rightarrow" to "\u2192", "leftarrow" to "\u2190",
        "gets" to "\u2190", "leftrightarrow" to "\u2194",
        "Rightarrow" to "\u21D2", "Leftarrow" to "\u21D0",
        "Leftrightarrow" to "\u21D4", "mapsto" to "\u21A6",
        "uparrow" to "\u2191", "downarrow" to "\u2193",
        "longrightarrow" to "\u27F6", "longleftarrow" to "\u27F5",
        "implies" to "\u27F9", "iff" to "\u27FA",
        // Dots
        "dots" to "\u2026", "ldots" to "\u2026", "cdots" to "\u22EF",
        "vdots" to "\u22EE", "ddots" to "\u22F1",
    )
}
