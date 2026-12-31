package com.lightchat.app.markdown

/** Opaque per-binding owner; the renderer never infers identity from raw text. */
internal class MarkdownOwnerToken

internal data class MarkdownRenderUpdate(
    val blocks: List<MarkdownBlock>,
    val resetViews: Boolean,
    val incremental: Boolean,
)

/** Pure render snapshot/cache lifecycle; actual view lifetime is chosen by this result. */
internal class MarkdownRenderSession {
    private data class Snapshot(
        val owner: MarkdownOwnerToken?,
        val source: String,
        val streaming: Boolean,
    )

    private val parseCache = MarkdownParseCache()
    private var snapshot: Snapshot? = null

    fun update(owner: MarkdownOwnerToken?, source: String, streaming: Boolean): MarkdownRenderUpdate? {
        val previous = snapshot
        val changedOwner = previous != null && previous.owner !== owner
        if (!changedOwner && previous != null &&
            previous.source == source && previous.streaming == streaming
        ) return null
        if (changedOwner) parseCache.reset()
        snapshot = Snapshot(owner, source, streaming)
        val blocks = try {
            parseCache.update(source)
        } catch (_: Exception) {
            emptyList()
        }
        // Equal raw text or block values do not imply the same interactive owner.
        return MarkdownRenderUpdate(blocks, resetViews = changedOwner, incremental = parseCache.lastIncremental)
    }

    fun currentOwner(): MarkdownOwnerToken? = snapshot?.owner

    fun isCurrent(owner: MarkdownOwnerToken?): Boolean =
        snapshot != null && snapshot?.owner === owner

    fun clear() {
        snapshot = null
        parseCache.reset()
    }
}
