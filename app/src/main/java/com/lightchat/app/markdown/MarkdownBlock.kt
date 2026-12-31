package com.lightchat.app.markdown

/**
 * Block-level Markdown model produced by [MarkdownParser].
 *
 * Blocks only model structure and plain text; inline styling (emphasis, code
 * spans, links) is parsed separately by [MarkdownInline] so that streaming
 * re-renders can reuse block views as long as the block sequence is stable.
 */
sealed interface MarkdownBlock {

    /**
     * A run of one or more non-blank paragraph lines. Soft line breaks are
     * preserved as `\n` inside [text].
     */
    data class Paragraph(val text: String) : MarkdownBlock

    /**
     * An ATX heading. [level] is in `1..6`; [text] never contains the leading
     * or closing `#` characters.
     */
    data class Heading(val level: Int, val text: String) : MarkdownBlock

    /**
     * A fenced code block. [language] is the first token of the info string
     * (empty when absent).
     *
     * [code] contains the lines between the opening and closing fences joined
     * with `\n`. A closed fence never adds the line break before the closing
     * fence, so a trailing blank line written inside the block survives (for
     * example ````
     * ```text
     * a
     *
     * ```
     * ```` yields `"a\n"`), while a block with no content lines yields `""`.
     * An unclosed fence that runs to end of input strips at most one trailing
     * line ending contributed by the source itself (so streaming `"```\na\n"`
     * yields `"a"`, and a deliberately written blank line before EOF yields
     * `"a\n"`). The line break before a closing fence is never part of [code].
     */
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock

    /** A list of `-` / `*` / `+` items; each item may span several lines. */
    data class BulletList(val items: List<String>) : MarkdownBlock

    /** A list of `1.` / `1)` items; each item may span several lines. */
    data class OrderedList(val items: List<String>) : MarkdownBlock

    /** A blockquote containing nested blocks. */
    data class Quote(val blocks: List<MarkdownBlock>) : MarkdownBlock

    /** A thematic break (`---`, `***`, `___`). */
    data object Divider : MarkdownBlock

    /**
     * A display math block delimited by `\[ ... \]` or `$$ ... $$`.
     *
     * [tex] is the raw TeX source with the outer delimiters removed. It is
     * formatted for display by [LatexFormatter] (never rendered raw).
     */
    data class MathBlock(val tex: String) : MarkdownBlock

    /**
     * A GFM pipe table. [alignments] is parallel to [headers]; every row in
     * [rows] has exactly `headers.size` cells (short rows are padded with
     * empty strings and extra cells are dropped).
     */
    data class Table(
        val headers: List<String>,
        val alignments: List<TableAlignment>,
        val rows: List<List<String>>,
    ) : MarkdownBlock
}

/** Column alignment parsed from a GFM table delimiter row. */
enum class TableAlignment { DEFAULT, LEFT, CENTER, RIGHT }
