package com.lightchat.app.markdown

/**
 * Pure block-list helpers used by the streaming renderer to decide which
 * already-bound block views can stay in place.
 */
object MarkdownBlockReuse {

    /**
     * Length of the longest prefix of [previous] that is structurally equal
     * (data-class equality) to the same prefix of [current]. Both inputs are
     * matched by position; the returned value is at most the smaller size.
     */
    fun commonPrefixLength(previous: List<MarkdownBlock>, current: List<MarkdownBlock>): Int {
        val limit = minOf(previous.size, current.size)
        var index = 0
        while (index < limit && previous[index] == current[index]) index++
        return index
    }

    /**
     * Number of unchanged leading blocks in [current] plus whether the changed
     * region is only the final block (the usual streaming grow case).
     */
    fun trailingChangeOnly(previous: List<MarkdownBlock>, current: List<MarkdownBlock>): Boolean {
        if (current.isEmpty()) return false
        return commonPrefixLength(previous, current) == current.size - 1
    }

    /**
     * Preserve an equal prefix, plus at most the old final block when a
     * verified same-owner raw stream append grew that block compatibly.
     * The retained growing block must be fully rebound (including its cursor).
     * Changes to earlier boundaries, block type, or table shape fall back to
     * replacement; callers clear all views independently on owner change.
     */
    fun retainedPrefixLength(
        previous: List<MarkdownBlock>,
        current: List<MarkdownBlock>,
        allowGrowingTail: Boolean,
    ): Int {
        val equal = commonPrefixLength(previous, current)
        if (!allowGrowingTail || equal != previous.lastIndex || equal !in current.indices) return equal
        return if (growsCompatibly(previous[equal], current[equal])) equal + 1 else equal
    }

    private fun growsCompatibly(old: MarkdownBlock, new: MarkdownBlock): Boolean = when (old) {
        is MarkdownBlock.Paragraph -> new is MarkdownBlock.Paragraph && new.text.startsWith(old.text)
        is MarkdownBlock.Heading -> new is MarkdownBlock.Heading &&
            old.level == new.level && new.text.startsWith(old.text)
        is MarkdownBlock.CodeBlock -> new is MarkdownBlock.CodeBlock &&
            old.language == new.language && new.code.startsWith(old.code)
        is MarkdownBlock.BulletList -> new is MarkdownBlock.BulletList &&
            growsAtEnd(old.items, new.items) { a, b -> b.startsWith(a) }
        is MarkdownBlock.OrderedList -> new is MarkdownBlock.OrderedList &&
            growsAtEnd(old.items, new.items) { a, b -> b.startsWith(a) }
        is MarkdownBlock.Quote -> new is MarkdownBlock.Quote &&
            retainedPrefixLength(old.blocks, new.blocks, true) == old.blocks.size
        is MarkdownBlock.MathBlock -> new is MarkdownBlock.MathBlock && new.tex.startsWith(old.tex)
        is MarkdownBlock.Table -> new is MarkdownBlock.Table &&
            old.headers == new.headers && old.alignments == new.alignments &&
            growsAtEnd(old.rows, new.rows) { a, b ->
                a.size == b.size && a.indices.all { b[it].startsWith(a[it]) }
            }
        MarkdownBlock.Divider -> new == MarkdownBlock.Divider
    }

    private inline fun <T> growsAtEnd(old: List<T>, new: List<T>, grows: (T, T) -> Boolean): Boolean =
        old.size <= new.size && old.indices.all { index ->
            if (index == old.lastIndex) grows(old[index], new[index]) else old[index] == new[index]
        }
}
