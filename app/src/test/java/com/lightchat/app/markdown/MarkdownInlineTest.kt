package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownInlineTest {

    private fun span(
        text: String,
        bold: Boolean = false,
        italic: Boolean = false,
        code: Boolean = false,
        link: String? = null,
    ) = InlineSpan(text, bold, italic, code, link)

    private fun plain(text: String) = listOf(span(text))

    // ----- plain text -----

    @Test
    fun parse_plainTextIsOneSpan() {
        assertEquals(plain("hello world"), MarkdownInline.parse("hello world"))
        assertEquals(emptyList<InlineSpan>(), MarkdownInline.parse(""))
    }

    @Test
    fun parse_plainTextKeepsNewlinesTabsAndSpaces() {
        assertEquals(plain("a\nb"), MarkdownInline.parse("a\nb"))
        assertEquals(plain("a  b\tc"), MarkdownInline.parse("a  b\tc"))
    }

    @Test
    fun parse_htmlIsNeverInterpreted() {
        assertEquals(plain("<b>bold</b>"), MarkdownInline.parse("<b>bold</b>"))
        assertEquals(plain("a < b"), MarkdownInline.parse("a < b"))
        assertEquals(plain("<script>alert(1)</script>"), MarkdownInline.parse("<script>alert(1)</script>"))
    }

    // ----- emphasis -----

    @Test
    fun parse_boldWithAsterisksAndUnderscores() {
        assertEquals(listOf(span("bold", bold = true)), MarkdownInline.parse("**bold**"))
        assertEquals(listOf(span("bold", bold = true)), MarkdownInline.parse("__bold__"))
    }

    @Test
    fun parse_italicWithAsterisksAndUnderscores() {
        assertEquals(listOf(span("it", italic = true)), MarkdownInline.parse("*it*"))
        assertEquals(listOf(span("it", italic = true)), MarkdownInline.parse("_it_"))
    }

    @Test
    fun parse_boldItalicTripleDelimiters() {
        assertEquals(listOf(span("x", bold = true, italic = true)), MarkdownInline.parse("***x***"))
        assertEquals(listOf(span("x", bold = true, italic = true)), MarkdownInline.parse("___x___"))
        assertEquals(listOf(span("x", bold = true)), MarkdownInline.parse("****x****"))
    }

    @Test
    fun parse_nestedEmphasisFlattensStyles() {
        assertEquals(
            listOf(
                span("a ", italic = true),
                span("b", bold = true, italic = true),
                span(" c", italic = true),
            ),
            MarkdownInline.parse("*a **b** c*"),
        )
        assertEquals(
            listOf(
                span("a ", bold = true),
                span("b", bold = true, italic = true),
                span(" c", bold = true),
            ),
            MarkdownInline.parse("**a *b* c**"),
        )
    }

    @Test
    fun parse_unmatchedDelimitersAreLiteral() {
        assertEquals(plain("**bold"), MarkdownInline.parse("**bold"))
        assertEquals(plain("*"), MarkdownInline.parse("*"))
        assertEquals(plain("**"), MarkdownInline.parse("**"))
        assertEquals(plain("__"), MarkdownInline.parse("__"))
        assertEquals(plain("a * b * c"), MarkdownInline.parse("a * b * c"))
        assertEquals(plain("2 * 3 * 4"), MarkdownInline.parse("2 * 3 * 4"))
    }

    @Test
    fun parse_underscoresInsideWordsAreLiteral() {
        assertEquals(plain("foo_bar_baz"), MarkdownInline.parse("foo_bar_baz"))
        assertEquals(plain("snake_case_name"), MarkdownInline.parse("snake_case_name"))
        assertEquals(plain("foo__bar__baz"), MarkdownInline.parse("foo__bar__baz"))
        assertEquals(
            listOf(span("a"), span("b", italic = true), span("c")),
            MarkdownInline.parse("a*b*c"),
        )
    }

    @Test
    fun parse_spacedAndAdjacentEmphasis() {
        assertEquals(
            listOf(span("a", italic = true), span(" "), span("b", italic = true)),
            MarkdownInline.parse("*a* *b*"),
        )
        assertEquals(
            listOf(span("a", bold = true), span("b")),
            MarkdownInline.parse("**a**b"),
        )
        assertEquals(
            listOf(span("a", bold = true), span(" "), span("b", italic = true)),
            MarkdownInline.parse("**a** *b*"),
        )
        assertEquals(
            listOf(span("a", bold = true), span(" "), span("b", italic = true)),
            MarkdownInline.parse("__a__ _b_"),
        )
    }

    @Test
    fun parse_emphasisWithPunctuationAndUnicode() {
        assertEquals(listOf(span("don't", bold = true)), MarkdownInline.parse("**don't**"))
        assertEquals(listOf(span("a.", italic = true)), MarkdownInline.parse("*a.*"))
        assertEquals(listOf(span("你好", bold = true)), MarkdownInline.parse("**你好**"))
        assertEquals(listOf(span("😀", italic = true)), MarkdownInline.parse("*😀*"))
    }

    @Test
    fun parse_boldPrefixFollowedByPlainWords() {
        assertEquals(
            listOf(span("old value", bold = true), span(" for x")),
            MarkdownInline.parse("**old value** for x"),
        )
    }

    // ----- inline code -----

    @Test
    fun parse_inlineCodeSpans() {
        assertEquals(listOf(span("code", code = true)), MarkdownInline.parse("`code`"))
        assertEquals(
            listOf(span("a ", code = false), span("b", code = true), span(" c")),
            MarkdownInline.parse("a `b` c"),
        )
        assertEquals(listOf(span("a ` b", code = true)), MarkdownInline.parse("``a ` b``"))
        assertEquals(listOf(span("`", code = true)), MarkdownInline.parse("`` ` ``"))
        assertEquals(listOf(span("a", code = true)), MarkdownInline.parse("` a `"))
        assertEquals(listOf(span(" a ", code = true)), MarkdownInline.parse("`  a  `"))
        assertEquals(listOf(span("a b", code = true)), MarkdownInline.parse("`a\nb`"))
    }

    @Test
    fun parse_unclosedOrEmptyCodeIsLiteral() {
        assertEquals(plain("`unclosed"), MarkdownInline.parse("`unclosed"))
        assertEquals(plain("``"), MarkdownInline.parse("``"))
        assertEquals(plain("````"), MarkdownInline.parse("````"))
    }

    @Test
    fun parse_emphasisInsideCodeIsNotInterpreted() {
        assertEquals(listOf(span("*a*", code = true)), MarkdownInline.parse("`*a*`"))
        assertEquals(listOf(span("x", bold = true, code = true)), MarkdownInline.parse("**`x`**"))
    }

    // ----- escapes -----

    @Test
    fun parse_backslashEscapes() {
        assertEquals(plain("*not italic*"), MarkdownInline.parse("\\*not italic\\*"))
        assertEquals(plain("`not code`"), MarkdownInline.parse("\\`not code\\`"))
        assertEquals(plain("[a](https://e.com)"), MarkdownInline.parse("\\[a](https://e.com)"))
        assertEquals(plain("\\"), MarkdownInline.parse("\\"))
        assertEquals(plain("\\a"), MarkdownInline.parse("\\a"))
        assertEquals(plain("_"), MarkdownInline.parse("\\_"))
        assertEquals(
            listOf(span("\\"), span("x", italic = true)),
            MarkdownInline.parse("\\\\*x*"),
        )
    }

    // ----- links -----

    @Test
    fun parse_inlineLinks() {
        assertEquals(
            listOf(span("a", link = "https://e.com")),
            MarkdownInline.parse("[a](https://e.com)"),
        )
        assertEquals(
            listOf(span("see "), span("docs", link = "https://e.com/d"), span(" now")),
            MarkdownInline.parse("see [docs](https://e.com/d) now"),
        )
        assertEquals(
            listOf(span("a", link = "https://e.com")),
            MarkdownInline.parse("[a](https://e.com \"title\")"),
        )
        assertEquals(
            listOf(span("a", link = "https://e.com")),
            MarkdownInline.parse("[a](<https://e.com>)"),
        )
        assertEquals(
            listOf(span("a", link = "https://e.com")),
            MarkdownInline.parse("[a]( https://e.com )"),
        )
        assertEquals(
            listOf(span("a", link = "https://E.com")),
            MarkdownInline.parse("[a](HTTPS://E.com)"),
        )
    }

    @Test
    fun parse_linkLabelsSupportEmphasisCodeAndEscapes() {
        assertEquals(
            listOf(
                span("bold", bold = true, link = "https://e.com"),
                span(" link", link = "https://e.com"),
            ),
            MarkdownInline.parse("[**bold** link](https://e.com)"),
        )
        assertEquals(
            listOf(span("code", code = true, link = "https://e.com")),
            MarkdownInline.parse("[`code`](https://e.com)"),
        )
        assertEquals(
            listOf(span("a]b", link = "https://e.com")),
            MarkdownInline.parse("[a\\]b](https://e.com)"),
        )
    }

    @Test
    fun parse_destinationsWithBalancedParentheses() {
        assertEquals(
            listOf(span("a", link = "https://e.com/x(y)")),
            MarkdownInline.parse("[a](https://e.com/x(y))"),
        )
        // An unbalanced closing parenthesis means the link is not well formed.
        val unbalanced = "[a](https://e.com/x(y)"
        assertEquals(plain(unbalanced), MarkdownInline.parse(unbalanced))
    }

    @Test
    fun parse_unsafeOrMalformedLinksNeverProduceUnsafeLinks() {
        // A syntactically complete link whose destination is not a safe http(s)
        // URL keeps its label as plain text; malformed syntax stays literal.
        val cases = listOf(
            "[a](javascript:alert(1))" to plain("a"),
            "[a](data:text/html,x)" to plain("a"),
            "[a](mailto:x@y.com)" to plain("a"),
            "[a](file:///etc/passwd)" to plain("a"),
            "[a](not a url)" to plain("a"),
            "[a]()" to plain("a"),
            "[a](https://)" to plain("a"),
            "[a](https://e.com and more)" to listOf(span("a", link = "https://e.com")),
            "[a]" to plain("[a]"),
            "[a](" to plain("[a]("),
            "[unclosed](https://e.com" to plain("[unclosed](https://e.com"),
            "](https://e.com)" to plain("](https://e.com)"),
        )
        for ((source, expected) in cases) {
            assertEquals("source: $source", expected, MarkdownInline.parse(source))
        }
    }

    // ----- images -----

    @Test
    fun parse_imageRendersAltTextOnly() {
        assertEquals(
            listOf(span("alt", bold = true)),
            MarkdownInline.parse("![**alt**](https://e.com/i.png)"),
        )
        assertEquals(
            plain("See img here"),
            MarkdownInline.parse("See ![img](https://e.com/i.png) here"),
        )
        // Image URLs are never loaded, so unsafe destinations simply render as alt text.
        assertEquals(plain("alt"), MarkdownInline.parse("![alt](javascript:x)"))
    }

    // ----- autolinks -----

    @Test
    fun parse_angleAutolinks() {
        assertEquals(
            listOf(span("https://example.com", link = "https://example.com")),
            MarkdownInline.parse("<https://example.com>"),
        )
        assertEquals(
            listOf(span("see "), span("http://a.b/x", link = "http://a.b/x"), span(".")),
            MarkdownInline.parse("see <http://a.b/x>."),
        )
    }

    @Test
    fun parse_nonHttpAngleBracketsAreLiteral() {
        for (source in listOf(
            "<mailto:a@b.com>",
            "<b>hi</b>",
            "<https://e.com/a b>",
            "<https://e.com",
            "<https://>",
            "<>",
        )) {
            assertEquals("source: $source", plain(source), MarkdownInline.parse(source))
        }
    }

    @Test
    fun parse_autolinksDoNotNestInsideLinkLabels() {
        assertEquals(
            listOf(span("<https://e.com>", link = "https://e.com/x")),
            MarkdownInline.parse("[<https://e.com>](https://e.com/x)"),
        )
    }

    // ----- robustness -----

    @Test
    fun parse_neverThrowsOnPathologicalInput() {
        val inputs = listOf(
            "*".repeat(2000),
            "_".repeat(2000),
            "**".repeat(1000),
            "***".repeat(500),
            "[".repeat(500),
            "](".repeat(500),
            "`".repeat(1000),
            "\\".repeat(500),
            "[".repeat(200) + "x" + "](https://e.com)".repeat(200),
            "![".repeat(200) + "x" + "](https://e.com)".repeat(200),
            "<".repeat(500) + "https://e.com" + ">".repeat(500),
            "*".repeat(1000) + "x" + "*".repeat(1000),
        )
        for (input in inputs) {
            val first = MarkdownInline.parse(input)
            val second = MarkdownInline.parse(input)
            assertEquals(first, second)
        }
    }

    @Test
    fun parse_isDeterministicAndCoversAllCharacters() {
        val source = "a **b `c` [d](https://e.com) \\*e\\* <https://f.com> 😀"
        val parsed = MarkdownInline.parse(source)
        assertEquals(parsed, MarkdownInline.parse(source))
        assertTrue(parsed.isNotEmpty())
        assertEquals(
            listOf(span("x", bold = true), span(" y")),
            MarkdownInline.parse("**x** y"),
        )
    }

    // ----- pathology / scale (linear-time regressions) -----

    /**
     * Each of these inputs used to rescan the remainder for every delimiter,
     * making 100k-character inputs quadratic. The 10-second ceiling is
     * intentionally loose so slow CI machines never flake; a quadratic scanner
     * at this size would take minutes rather than seconds.
     */
    @Test
    fun parse_openBracketsScaleWithoutClosingBracket() {
        val source = "[".repeat(100_000)
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(plain(source), result)
        assertTrue("open brackets took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun parse_bracketsWithTrailingCloseButNoDestinationScale() {
        val source = "[".repeat(100_000) + "]"
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(plain(source), result)
        assertTrue("brackets took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun parse_openAngleBracketsScale() {
        val source = "<".repeat(100_000)
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(plain(source), result)
        assertTrue("angle brackets took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun parse_openAngleBracketsWithClosingBracketScale() {
        val source = "<".repeat(100_000) + ">"
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(plain(source), result)
        assertTrue("angle brackets with close took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun parse_unmatchedBacktickRunScales() {
        val source = "`".repeat(100_000)
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(plain(source), result)
        assertTrue("backticks took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun parse_mismatchedEmphasisRunsScale() {
        val source = "*".repeat(50_000) + "_".repeat(50_000)
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(plain(source), result)
        assertTrue("mismatched emphasis took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun parse_largeMatchedEmphasisScales() {
        val source = "*".repeat(50_000) + "x" + "*".repeat(50_000)
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(listOf(span("x", bold = true)), result)
        assertTrue("matched emphasis took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun parse_manyInlineLinksScale() {
        val source = "[a](https://e.com)".repeat(20_000)
        val started = System.nanoTime()
        val result = MarkdownInline.parse(source)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(listOf(span("a".repeat(20_000), link = "https://e.com")), result)
        assertTrue("many links took ${elapsedMs}ms", elapsedMs < 10_000)
    }
}
