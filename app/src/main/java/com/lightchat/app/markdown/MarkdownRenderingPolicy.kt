package com.lightchat.app.markdown

/**
 * Rendering thresholds for markdown content in [com.lightchat.app.ui.MarkdownView].
 */
object MarkdownRenderingPolicy {

    /**
     * Code blocks longer than this many chars are rendered as plain text: no
     * [android.text.SpannableStringBuilder] rebuild and no text selection on
     * every streaming tick. The full code is still stored for copying.
     */
    const val MAX_SPANNABLE_CODE_LENGTH: Int = 200_000

    /** Whether a code block of [codeLength] chars should avoid span building. */
    fun usePlainTextForCode(codeLength: Int): Boolean = codeLength > MAX_SPANNABLE_CODE_LENGTH

    /** Maximum table rows rendered per table block (extra rows become a count row). */
    const val MAX_TABLE_RENDER_ROWS: Int = 200

    /** Maximum table columns rendered per table block (extra columns become `…`). */
    const val MAX_TABLE_RENDER_COLUMNS: Int = 24

    /** Maximum characters of a single table cell fed to the inline parser. */
    const val MAX_TABLE_CELL_CHARS: Int = 2_000

    /** Whether a table with [columnCount] columns needs the trailing `…` column. */
    fun tableIsColumnTruncated(columnCount: Int): Boolean =
        columnCount > MAX_TABLE_RENDER_COLUMNS

    /** Number of real columns rendered when a table has [columnCount] columns. */
    fun tableVisibleColumns(columnCount: Int): Int =
        if (tableIsColumnTruncated(columnCount)) MAX_TABLE_RENDER_COLUMNS - 1 else columnCount

    /** Number of body rows rendered when a table has [rowCount] rows. */
    fun tableVisibleRows(rowCount: Int): Int = minOf(rowCount, MAX_TABLE_RENDER_ROWS)
}
