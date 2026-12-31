package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {

    private fun para(text: String) = MarkdownBlock.Paragraph(text)
    private fun heading(level: Int, text: String) = MarkdownBlock.Heading(level, text)
    private fun code(language: String, code: String) = MarkdownBlock.CodeBlock(language, code)
    private fun bullets(vararg items: String) = MarkdownBlock.BulletList(items.toList())
    private fun ordered(vararg items: String) = MarkdownBlock.OrderedList(items.toList())
    private fun quote(vararg blocks: MarkdownBlock) = MarkdownBlock.Quote(blocks.toList())
    private val divider = MarkdownBlock.Divider

    // ----- empty / paragraphs -----

    @Test
    fun parse_emptyAndBlankSourcesReturnEmptyList() {
        assertEquals(emptyList<MarkdownBlock>(), MarkdownParser.parse(""))
        assertEquals(emptyList<MarkdownBlock>(), MarkdownParser.parse("   "))
        assertEquals(emptyList<MarkdownBlock>(), MarkdownParser.parse("\n\n\n"))
        assertEquals(emptyList<MarkdownBlock>(), MarkdownParser.parse("\t \n  \r\n"))
    }

    @Test
    fun parse_singleParagraph() {
        assertEquals(listOf(para("Hello world")), MarkdownParser.parse("Hello world"))
        assertEquals(listOf(para("Hello")), MarkdownParser.parse("  Hello  "))
    }

    @Test
    fun parse_paragraphKeepsSoftLineBreaksAndTrimsEachLine() {
        assertEquals(
            listOf(para("line one\nline two\nline three")),
            MarkdownParser.parse("  line one  \n line two\n\tline three\t"),
        )
    }

    @Test
    fun parse_paragraphsSeparatedByBlankLines() {
        assertEquals(
            listOf(para("first"), para("second"), para("third")),
            MarkdownParser.parse("first\n\n\nsecond\n \nthird"),
        )
    }

    // ----- headings -----

    @Test
    fun parse_allAtxHeadingLevels() {
        assertEquals(listOf(heading(1, "One")), MarkdownParser.parse("# One"))
        assertEquals(listOf(heading(2, "Two")), MarkdownParser.parse("## Two"))
        assertEquals(listOf(heading(3, "Three")), MarkdownParser.parse("### Three"))
        assertEquals(listOf(heading(4, "Four")), MarkdownParser.parse("#### Four"))
        assertEquals(listOf(heading(5, "Five")), MarkdownParser.parse("##### Five"))
        assertEquals(listOf(heading(6, "Six")), MarkdownParser.parse("###### Six"))
    }

    @Test
    fun parse_headingRequiresSpaceAfterHashes() {
        assertEquals(listOf(para("#NoSpace")), MarkdownParser.parse("#NoSpace"))
        assertEquals(listOf(para("####### Seven")), MarkdownParser.parse("####### Seven"))
    }

    @Test
    fun parse_headingStripsOptionalClosingHashes() {
        assertEquals(listOf(heading(2, "Title")), MarkdownParser.parse("## Title ##"))
        assertEquals(listOf(heading(2, "Title")), MarkdownParser.parse("## Title ###  "))
        assertEquals(listOf(heading(2, "C#")), MarkdownParser.parse("## C#"))
        assertEquals(listOf(heading(2, "C#")), MarkdownParser.parse("## C# ##"))
        assertEquals(listOf(heading(3, "")), MarkdownParser.parse("###"))
        assertEquals(listOf(heading(3, "")), MarkdownParser.parse("### ###"))
    }

    @Test
    fun parse_headingAllowsUpToThreeSpacesOfIndentation() {
        assertEquals(listOf(heading(2, "Indented")), MarkdownParser.parse("   ## Indented"))
        assertEquals(listOf(para("## Too deep")), MarkdownParser.parse("    ## Too deep"))
    }

    @Test
    fun parse_adjacentHeadingsDoNotNeedBlankLines() {
        assertEquals(
            listOf(heading(1, "A"), heading(2, "B")),
            MarkdownParser.parse("# A\n## B"),
        )
    }

    // ----- fenced code blocks -----

    @Test
    fun parse_fencedCodeBlockWithLanguage() {
        assertEquals(
            listOf(code("kotlin", "val x = 1\nval y = 2")),
            MarkdownParser.parse("```kotlin\nval x = 1\nval y = 2\n```"),
        )
    }

    @Test
    fun parse_fenceWithoutLanguageBackticksAndTildes() {
        assertEquals(listOf(code("", "plain")), MarkdownParser.parse("```\nplain\n```"))
        assertEquals(listOf(code("", "plain")), MarkdownParser.parse("~~~\nplain\n~~~"))
    }

    @Test
    fun parse_fenceLanguageIsFirstInfoToken() {
        assertEquals(
            listOf(code("kotlin", "println(1)")),
            MarkdownParser.parse("```kotlin title=\"x\" linenos\nprintln(1)\n```"),
        )
        assertEquals(
            listOf(code("python", "print(1)")),
            MarkdownParser.parse("```  python  \nprint(1)\n```"),
        )
        assertEquals(
            listOf(code("c++", "int x;")),
            MarkdownParser.parse("```c++\nint x;\n```"),
        )
        assertEquals(
            listOf(code("kotlin", "x")),
            MarkdownParser.parse("```kotlin\thello\nx\n```"),
        )
    }

    @Test
    fun parse_unclosedFenceIsStillOneCodeBlockFromItsOpening() {
        assertEquals(
            listOf(code("python", "print(1)")),
            MarkdownParser.parse("```python\nprint(1)"),
        )
        assertEquals(
            listOf(para("text"), code("python", "print(1)")),
            MarkdownParser.parse("text\n```python\nprint(1)\n"),
        )
        assertEquals(listOf(code("", "")), MarkdownParser.parse("```"))
        assertEquals(listOf(code("kotlin", "")), MarkdownParser.parse("```kotlin\n"))
        assertEquals(
            listOf(code("kotlin", "fun main() {\n    println(1)")),
            MarkdownParser.parse("```kotlin\nfun main() {\n    println(1)"),
        )
    }

    @Test
    fun parse_codePreservesInternalBlankLinesAndIndentation() {
        assertEquals(
            listOf(code("", "\nfirst line\n\n  indented\n\nlast line")),
            MarkdownParser.parse("```\n\nfirst line\n\n  indented\n\nlast line\n```"),
        )
    }

    @Test
    fun parse_longerFenceAllowsShorterFencesInside() {
        assertEquals(
            listOf(code("", "```\ninner\n```")),
            MarkdownParser.parse("````\n```\ninner\n```\n````"),
        )
        assertEquals(
            listOf(code("", "```\ncode\n```")),
            MarkdownParser.parse("~~~~\n```\ncode\n```\n~~~~"),
        )
    }

    @Test
    fun parse_closingFenceMayBeLongerThanOpening() {
        assertEquals(
            listOf(code("", "a"), code("", "")),
            MarkdownParser.parse("```\na\n````\n```"),
        )
    }

    @Test
    fun parse_closeFenceStripsTrailingSpacesOnly() {
        assertEquals(
            listOf(code("", "a")),
            MarkdownParser.parse("```\na\n```   "),
        )
        // "``` trailing" is not a closing fence, so it stays in the code.
        assertEquals(
            listOf(code("", "a\n``` trailing")),
            MarkdownParser.parse("```\na\n``` trailing"),
        )
    }

    @Test
    fun parse_backtickFenceInfoCannotContainBacktick() {
        assertEquals(
            listOf(para("``` a`b")),
            MarkdownParser.parse("``` a`b"),
        )
        // Tilde fences accept backticks in their info string.
        assertEquals(
            listOf(code("a`b", "code")),
            MarkdownParser.parse("~~~ a`b\ncode\n~~~"),
        )
    }

    @Test
    fun parse_fenceAllowsUpToThreeSpacesOfIndentation() {
        assertEquals(
            listOf(code("js", "x")),
            MarkdownParser.parse("   ```js\nx\n   ```"),
        )
    }

    @Test
    fun parse_paragraphInterruptedByFenceWithoutBlankLine() {
        assertEquals(
            listOf(para("para"), code("js", "x"), para("after")),
            MarkdownParser.parse("para\n```js\nx\n```\nafter"),
        )
    }

    // ----- lists -----

    @Test
    fun parse_bulletList() {
        assertEquals(
            listOf(bullets("one", "two", "three")),
            MarkdownParser.parse("- one\n- two\n- three"),
        )
        assertEquals(
            listOf(bullets("a", "b", "c")),
            MarkdownParser.parse("* a\n+ b\n- c"),
        )
        assertEquals(listOf(bullets("item")), MarkdownParser.parse("- item"))
        assertEquals(listOf(bullets("")), MarkdownParser.parse("-"))
        assertEquals(listOf(bullets("a", "")), MarkdownParser.parse("- a\n- ")) 
    }

    @Test
    fun parse_orderedList() {
        assertEquals(
            listOf(ordered("one", "two", "three")),
            MarkdownParser.parse("1. one\n2. two\n3. three"),
        )
        assertEquals(
            listOf(ordered("a", "b")),
            MarkdownParser.parse("1) a\n2) b"),
        )
        assertEquals(
            listOf(ordered("nine", "ten")),
            MarkdownParser.parse("9. nine\n10. ten"),
        )
        assertEquals(listOf(ordered("")), MarkdownParser.parse("1."))
        assertEquals(
            listOf(para("1.5 is a number")),
            MarkdownParser.parse("1.5 is a number"),
        )
        assertEquals(
            listOf(para("1234567890. too long")),
            MarkdownParser.parse("1234567890. too long"),
        )
    }

    @Test
    fun parse_listItemContinuationLines() {
        assertEquals(
            listOf(bullets("first line\ncontinued\nmore")),
            MarkdownParser.parse("- first line\n  continued\n  more"),
        )
        assertEquals(
            listOf(bullets("a\nb", "c")),
            MarkdownParser.parse("- a\n  b\n- c"),
        )
        assertEquals(
            listOf(bullets("a\ncontinued")),
            MarkdownParser.parse("- a\n\tcontinued"),
        )
    }

    @Test
    fun parse_looseListAcrossBlankLines() {
        assertEquals(
            listOf(bullets("a", "b")),
            MarkdownParser.parse("- a\n\n- b"),
        )
        assertEquals(
            listOf(ordered("a", "b")),
            MarkdownParser.parse("1. a\n\n\n2. b"),
        )
    }

    @Test
    fun parse_listEndsWhenParagraphStarts() {
        assertEquals(
            listOf(bullets("a"), para("paragraph")),
            MarkdownParser.parse("- a\n\nparagraph"),
        )
        assertEquals(
            listOf(bullets("a"), para("paragraph")),
            MarkdownParser.parse("- a\nparagraph"),
        )
        assertEquals(
            listOf(ordered("a"), bullets("b")),
            MarkdownParser.parse("1. a\n- b"),
        )
        assertEquals(
            listOf(bullets("a"), ordered("b")),
            MarkdownParser.parse("- a\n1. b"),
        )
    }

    @Test
    fun parse_indentedNestedMarkersAreFlattenedIntoTheOuterList() {
        assertEquals(
            listOf(bullets("a", "nested", "b")),
            MarkdownParser.parse("- a\n  - nested\n- b"),
        )
    }

    @Test
    fun parse_listAfterParagraphWithoutBlankLine() {
        assertEquals(
            listOf(para("intro"), bullets("a", "b")),
            MarkdownParser.parse("intro\n- a\n- b"),
        )
    }

    // ----- blockquotes -----

    @Test
    fun parse_blockquoteWithMultipleLinesIsOneParagraph() {
        assertEquals(
            listOf(quote(para("quoted\nsecond line"))),
            MarkdownParser.parse("> quoted\n> second line"),
        )
        assertEquals(
            listOf(quote(para("no space"))),
            MarkdownParser.parse(">no space"),
        )
    }

    @Test
    fun parse_blockquoteWithBlankQuotedLineAndNestedBlocks() {
        assertEquals(
            listOf(quote(para("para"), heading(1, "head"))),
            MarkdownParser.parse("> para\n>\n> # head"),
        )
        assertEquals(
            listOf(quote(bullets("a", "b"))),
            MarkdownParser.parse("> - a\n> - b"),
        )
        assertEquals(
            listOf(quote(code("", "code"))),
            MarkdownParser.parse("> ```\n> code\n> ```"),
        )
    }

    @Test
    fun parse_nestedBlockquotes() {
        assertEquals(
            listOf(quote(quote(para("nested")))),
            MarkdownParser.parse("> > nested"),
        )
        assertEquals(
            listOf(quote(para("outer"), quote(para("inner")), para("outer again"))),
            MarkdownParser.parse("> outer\n> > inner\n> outer again"),
        )
    }

    @Test
    fun parse_blockquoteEndsAtLineWithoutMarker() {
        assertEquals(
            listOf(quote(para("quote")), para("after")),
            MarkdownParser.parse("> quote\nafter"),
        )
    }

    @Test
    fun parse_blockquoteAllowsUpToThreeSpacesOfIndentation() {
        assertEquals(
            listOf(quote(para("q"))),
            MarkdownParser.parse("   > q"),
        )
    }

    @Test
    fun parse_deeplyNestedBlockquotesAreBounded() {
        val blocks = MarkdownParser.parse(">".repeat(100) + " text")
        assertEquals(1, blocks.size)
        assertTrue(blocks.first() is MarkdownBlock.Quote)

        var depth = 0
        var current: MarkdownBlock? = blocks.first()
        while (current is MarkdownBlock.Quote) {
            depth++
            current = current.blocks.firstOrNull()
        }
        assertTrue("quote nesting should stay bounded, was $depth", depth in 1..12)
        assertTrue(current is MarkdownBlock.Paragraph)
    }

    // ----- horizontal rules -----

    @Test
    fun parse_horizontalRules() {
        assertEquals(listOf(divider), MarkdownParser.parse("---"))
        assertEquals(listOf(divider), MarkdownParser.parse("***"))
        assertEquals(listOf(divider), MarkdownParser.parse("___"))
        assertEquals(listOf(divider), MarkdownParser.parse("- - -"))
        assertEquals(listOf(divider), MarkdownParser.parse("  * * *  "))
        assertEquals(listOf(divider), MarkdownParser.parse("****"))
    }

    @Test
    fun parse_shortDashRunIsParagraphNotRule() {
        assertEquals(listOf(para("--")), MarkdownParser.parse("--"))
    }

    @Test
    fun parse_ruleInterruptsParagraph() {
        assertEquals(
            listOf(para("text"), divider, para("more")),
            MarkdownParser.parse("text\n---\nmore"),
        )
    }

    // ----- integration -----

    @Test
    fun parse_paragraphInterruptedByHeadingWithoutBlankLine() {
        assertEquals(
            listOf(para("para"), heading(1, "Heading"), para("more")),
            MarkdownParser.parse("para\n# Heading\nmore"),
        )
    }

    @Test
    fun parse_mixedDocument() {
        val source = """
            # Title

            Intro paragraph
            with two lines.

            - first
            - second

            > quoted **text**

            ```kotlin
            val x = 1
            ```

            ---

            1. one
            2. two
        """.trimIndent()

        assertEquals(
            listOf(
                heading(1, "Title"),
                para("Intro paragraph\nwith two lines."),
                bullets("first", "second"),
                quote(para("quoted **text**")),
                code("kotlin", "val x = 1"),
                divider,
                ordered("one", "two"),
            ),
            MarkdownParser.parse(source),
        )
    }

    @Test
    fun parse_crlfAndCrLineEndings() {
        assertEquals(listOf(para("a"), para("b")), MarkdownParser.parse("a\r\n\r\nb"))
        assertEquals(listOf(para("a"), para("b")), MarkdownParser.parse("a\r\rb"))
        assertEquals(
            listOf(heading(1, "T"), para("x"), bullets("i", "j")),
            MarkdownParser.parse("# T\r\n\r\nx\r\n- i\r\n- j"),
        )
    }

    @Test
    fun parse_streamingPrefixProducesStableLeadingBlocks() {
        val full = "# Title\n\nSome text\n\n```kotlin\nval a = 1\n```"
        val prefixes = listOf("# Title", "# Title\n", "# Title\n\nSome", "# Title\n\nSome text\n", full)
        for (prefix in prefixes) {
            val blocks = MarkdownParser.parse(prefix)
            assertTrue(blocks.isNotEmpty())
            assertEquals(heading(1, "Title"), blocks.first())
        }
        // Half-written code fence is already rendered as code.
        val partial = MarkdownParser.parse("# Title\n\n```kotlin\nval a =")
        assertEquals(listOf(heading(1, "Title"), code("kotlin", "val a =")), partial)
    }

    @Test
    fun parse_neverThrowsOnPathologicalInput() {
        val inputs = listOf(
            "`".repeat(1000),
            "```",
            "``````",
            "*".repeat(500),
            ">".repeat(100),
            "#".repeat(80),
            "- ".repeat(200),
            "1.".repeat(200),
            "\\",
            "\u0000hello",
            "a".repeat(10000),
            "~~~".repeat(100),
            "> ".repeat(200),
        )
        for (input in inputs) {
            val blocks = MarkdownParser.parse(input)
            assertTrue("expected at least one block for ${input.take(10)}…", blocks.isNotEmpty())
        }
        assertEquals(listOf(para("a".repeat(10000))), MarkdownParser.parse("a".repeat(10000)))
    }

    // ----- fence trailing newline semantics (closed vs unclosed EOF) -----

    @Test
    fun parse_closedFenceKeepsOneTrailingBlankLine() {
        assertEquals(listOf(code("", "a\n")), MarkdownParser.parse("```\na\n\n```"))
    }

    @Test
    fun parse_closedFenceKeepsTwoTrailingBlankLines() {
        assertEquals(listOf(code("", "a\n\n")), MarkdownParser.parse("```\na\n\n\n```"))
    }

    @Test
    fun parse_closedEmptyFenceHasEmptyCode() {
        assertEquals(listOf(code("", "")), MarkdownParser.parse("```\n```"))
        assertEquals(listOf(code("", "")), MarkdownParser.parse("```\n\n```"))
        // Two blank lines inside a closed fence are one real blank line plus
        // the line break before the closing fence (not content).
        assertEquals(listOf(code("", "\n")), MarkdownParser.parse("```\n\n\n```"))
        assertEquals(listOf(code("", "")), MarkdownParser.parse("```\n```\n"))
    }

    @Test
    fun parse_unclosedFenceStripsAtMostOneTrailingLineEnding() {
        // EOF newline is a line terminator, not a blank content line.
        assertEquals(listOf(code("", "a")), MarkdownParser.parse("```\na\n"))
        assertEquals(listOf(code("", "a")), MarkdownParser.parse("```\na"))
        // One intentionally blank line before EOF survives.
        assertEquals(listOf(code("", "a\n")), MarkdownParser.parse("```\na\n\n"))
        assertEquals(listOf(code("", "a\n\n")), MarkdownParser.parse("```\na\n\n\n"))
        assertEquals(listOf(code("", "")), MarkdownParser.parse("```\n"))
        assertEquals(listOf(code("", "")), MarkdownParser.parse("```\n\n"))
        assertEquals(listOf(code("", "\n")), MarkdownParser.parse("```\n\n\n"))
    }

    @Test
    fun parse_closedAndUnclosedFencesDifferOnlyByTheClosingLine() {
        val payloads = listOf("", "a", "a\n", "a\n\n", "\na", "a\n\nb")
        for (payload in payloads) {
            val closed = MarkdownParser.parse("```\n$payload\n```")
            val unclosed = MarkdownParser.parse("```\n$payload" + "\n")
            assertEquals(
                "closed/unclosed changed the code content for payload ${payload.replace("\n", "\\n")}",
                closed,
                unclosed,
            )
        }
    }

    @Test
    fun parse_emptyQuotedLineProducesEmptyQuoteBlock() {
        assertEquals(listOf(quote()), MarkdownParser.parse(">"))
        assertEquals(listOf(quote()), MarkdownParser.parse(">   "))
    }
}
