package com.lightchat.app.markdown

/**
 * Incremental parse cache for raw source documents that grow at the end.
 *
 * An appended fragment may change the final logical line and the preceding
 * block's boundary (table delimiter lookahead, table/list continuation, or
 * a heading/divider that turns into plain text). The restart rule includes the
 * previous block when that boundary can change; equal blocks at the same raw
 * position retain their original instances.
 *
 * A verified append uses the recorded raw UTF-16 offset and logical line of
 * the restart block. Non-append edits parse the full document.
 */
class MarkdownParseCache {

    private var rawSource: String = ""
    private var logicalLineCount = 0
    private var blockStartLines: IntArray = IntArray(0)
    private var blockStartOffsets: IntArray = IntArray(0)
    private var blocks: List<MarkdownBlock> = emptyList()

    /** Whether the most recent successful update used the verified append path. */
    var lastIncremental: Boolean = false
        private set

    /** Actual number of lines passed to the block parser on the last successful update. */
    var lastReparsedLineCount: Int = 0
        private set

    /** Actual number of line values materialized by the last successful scanner. */
    var lastTokenizedLineCount: Int = 0
        private set

    /** Raw UTF-16 code units processed by that scanner, excluding snapshot prefix comparison. */
    var lastTokenizedCharCount: Int = 0
        private set

    fun blocks(): List<MarkdownBlock> = blocks

    /** Absolute 0-based logical source line and raw UTF-16 offset of each block. */
    fun blockStartLines(): IntArray = blockStartLines.copyOf()
    fun blockStartOffsets(): IntArray = blockStartOffsets.copyOf()

    fun reset() {
        rawSource = ""
        logicalLineCount = 0
        blockStartLines = IntArray(0)
        blockStartOffsets = IntArray(0)
        blocks = emptyList()
        clearLastWork()
    }

    private fun clearLastWork() {
        lastIncremental = false
        lastReparsedLineCount = 0
        lastTokenizedLineCount = 0
        lastTokenizedCharCount = 0
    }

    /**
     * Parses [source], reusing the previous result when the raw snapshot only
     * appended text. Full parsing is the safe fallback for non-append edits
     * and inconsistent cache state.
     */
    fun update(source: String): List<MarkdownBlock> {
        if (source.isEmpty()) {
            reset()
            return emptyList()
        }
        if (source == rawSource) {
            clearLastWork()
            return blocks
        }
        try {
            if (
                rawSource.isNotEmpty() &&
                blocks.isNotEmpty() &&
                blockStartLines.size == blocks.size &&
                blockStartOffsets.size == blocks.size &&
                source.startsWith(rawSource)
            ) {
                val prefixCount = restartBlockIndex()
                val startLine = blockStartLines[prefixCount]
                val startOffset = blockStartOffsets[prefixCount]
                val suffix = try {
                    MarkdownParser.parseSuffix(source, startOffset, startLine)
                } catch (_: Exception) {
                    null
                }
                if (suffix != null &&
                    suffix.blockStartLines.size == suffix.blocks.size &&
                    suffix.blockStartOffsets.size == suffix.blocks.size
                ) {
                    val merged = ArrayList<MarkdownBlock>(prefixCount + suffix.blocks.size)
                    for (index in 0 until prefixCount) merged.add(blocks[index])
                    for (index in suffix.blocks.indices) {
                        val oldIndex = prefixCount + index
                        val replacement = suffix.blocks[index]
                        val same = oldIndex < blocks.size &&
                            blockStartLines[oldIndex] == suffix.blockStartLines[index] &&
                            blockStartOffsets[oldIndex] == suffix.blockStartOffsets[index] &&
                            blocks[oldIndex] == replacement
                        merged.add(if (same) blocks[oldIndex] else replacement)
                    }
                    val mergedLines = IntArray(merged.size)
                    val mergedOffsets = IntArray(merged.size)
                    for (index in 0 until prefixCount) {
                        mergedLines[index] = blockStartLines[index]
                        mergedOffsets[index] = blockStartOffsets[index]
                    }
                    for (index in suffix.blocks.indices) {
                        mergedLines[prefixCount + index] = suffix.blockStartLines[index]
                        mergedOffsets[prefixCount + index] = suffix.blockStartOffsets[index]
                    }
                    rawSource = source
                    logicalLineCount = suffix.lineCount
                    blocks = merged
                    blockStartLines = mergedLines
                    blockStartOffsets = mergedOffsets
                    publishWork(suffix, incremental = true)
                    return blocks
                }
            }
            val document = MarkdownParser.parseDocument(source)
            rawSource = source
            logicalLineCount = document.lineCount
            blocks = document.blocks
            blockStartLines = document.blockStartLines
            blockStartOffsets = document.blockStartOffsets
            publishWork(document, incremental = false)
            return blocks
        } catch (_: Exception) {
            reset()
            // Keep text visible if the structured parser encountered an unexpected failure.
            return MarkdownParser.parse(source)
        }
    }

    private fun publishWork(document: MarkdownParser.ParsedDocument, incremental: Boolean) {
        lastIncremental = incremental
        lastReparsedLineCount = document.reparsedLineCount
        lastTokenizedLineCount = document.tokenizedLineCount
        lastTokenizedCharCount = document.tokenizedCharCount
    }

    /**
     * Only the old final line can be changed by an append. Table recognition
     * also inspects the line after its header. Include one prior block if
     * a classification/continuation at the trailing start can change.
     */
    private fun restartBlockIndex(): Int {
        val lastIndex = blocks.lastIndex
        if (lastIndex == 0) return 0
        val oldLastLine = logicalLineCount - 1
        val trailingStart = blockStartLines[lastIndex]
        val trailingBlock = blocks[lastIndex]
        val previousBoundaryCanChange = trailingStart == oldLastLine ||
            (trailingStart == oldLastLine - 1 &&
                (trailingBlock is MarkdownBlock.Paragraph || trailingBlock is MarkdownBlock.Table))
        return if (previousBoundaryCanChange) lastIndex - 1 else lastIndex
    }
}
