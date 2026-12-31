package com.lightchat.app.ui.chat

import com.lightchat.app.data.document.DocumentKind
import com.lightchat.app.domain.ConversationTree
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThinkingLevel

/** The kind of a transient banner shown above the composer. */
enum class NoticeKind { INFO, ERROR }

/** Optional action attached to a banner. */
enum class NoticeAction { OPEN_SETTINGS, OPEN_SEARCH_SETTINGS }

/** A transient banner message. Not persisted. */
data class ChatNotice(
    val kind: NoticeKind,
    val message: String,
    val action: NoticeAction? = null,
)

/**
 * An attachment imported into app-private storage and waiting to be sent with
 * the next message. Metadata only reaches the database when the message is
 * inserted; the file is removed if the pending item is removed or the draft
 * is discarded.
 */
data class PendingAttachment(
    val id: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val localPath: String,
    val documentKind: DocumentKind? = null,
    val estimatedTokens: Int = 0,
)

/**
 * Where a message's siblings sit among each other. Branch controls are shown only
 * when there is more than one sibling; the ordering itself comes from
 * [com.lightchat.app.domain.ConversationTree.siblings].
 */
data class BranchInfo(
    val position: Int,
    val total: Int,
    val previousId: String?,
    val nextId: String?,
) {
    val hasBranches: Boolean get() = total > 1
}

/**
 * Immutable snapshot rendered by the chat screen. The visible message list is
 * always the active path ([ConversationTree.activePath]); the raw store is
 * [allMessages].
 */
data class ChatUiState(
    val loaded: Boolean = false,
    /** Opaque ownership token of the visible composer scope. */
    val draftToken: String? = null,
    val conversations: List<Conversation> = emptyList(),
    /** Null means the new-chat draft: nothing is stored until the first send. */
    val conversation: Conversation? = null,
    val allMessages: List<MessageNode> = emptyList(),
    val messages: List<MessageNode> = emptyList(),
    val branchInfo: Map<String, BranchInfo> = emptyMap(),
    val profiles: List<ApiProfile> = emptyList(),
    val modelsByProfile: Map<String, List<ModelInfo>> = emptyMap(),
    val selectedProfileId: String? = null,
    val selectedModelId: String? = null,
    val selectedModelLabel: String? = null,
    /** How this conversation (or the draft) uses web search. */
    val searchMode: SearchMode = SearchMode.AUTO,
    /** Reasoning effort requested for this conversation (new chats start at LOW). */
    val thinkingLevel: ThinkingLevel = ThinkingLevel.LOW,
    /** Sampling/context limits for this conversation. */
    val generationParams: GenerationParams = GenerationParams.newConversationDefaults(),
    /** True while a search request for the active run is in flight. */
    val searching: Boolean = false,
    /** Only the currently displayed stream's retained, deduplicated sources. */
    val liveSourceCount: Int = 0,
    /** True while a generation (connect, stream, persist) is in progress. */
    val streaming: Boolean = false,
    /** The message currently being generated, or null. */
    val streamingMessageId: String? = null,
    val notice: ChatNotice? = null,
    /** Images imported for the next send, shown above the composer. */
    val pendingAttachments: List<PendingAttachment> = emptyList(),
    /** Estimated or provider-reported context use for the active branch. */
    val contextUsage: ContextUsage? = null,
    /** Sum of every persisted usage in this conversation, including all branches. */
    val sessionUsage: TokenUsageTotals? = null,
    /** True storage identity, not a visual badge or a persisted Conversation id. */
    val activeTarget: ChatTarget? = null,
    val activeRunIdentity: RunIdentity? = null,
    /** Temporary text-only mode cannot import ordinary durable attachment files. */
    val canImportAttachments: Boolean = true,
    /** Actual ordinary registry projection. No request text or credentials. */
    val ordinaryRunStates: List<ConversationRunState> = emptyList(),
    val ordinaryRunLimit: Int = ConversationRunRegistry.DEFAULT_LIMIT,
    val ordinaryActiveCount: Int = 0,
    val ordinaryQueuedCount: Int = 0,
    /** Exact process-only birth reservation, only while its ordinary draft owns the visible screen. */
    val firstDraftAttemptId: String? = null,
    val firstDraftPhase: ConversationRunPhase? = null,
    /** Temporary remains a separate foreground-only path. */
    val canEnterTemporary: Boolean = false,
    /** A confirmed parameter save is still pending; cannot admit another request. */
    val generationSaving: Boolean = false,
    /** Proof for the exact current streamingMessageId's raw UTF-16 reasoning:
     * only append-only data without any '<' marker; null is not a proof.
     * Presentation may use a bounded plain viewport, never a raw marker. */
    val liveReasoningPlainLength: Int? = null,
) {
    /** True when a send would be possible: a model is selected and usable. */
    val hasUsableModel: Boolean
        get() = selectedProfileId != null && selectedModelId != null

    /** True when no profile is configured at all. */
    val noProfiles: Boolean
        get() = profiles.isEmpty()

    val draft: Boolean get() = conversation == null
}

/** Result of resolving the display path and branch metadata for a state. */
internal data class ChatPathSnapshot(
    val path: List<MessageNode>,
    val branchInfo: Map<String, BranchInfo>,
    val reused: Boolean,
)

/**
 * Caches the active path and branch metadata across publishes.
 *
 * The streaming ticker republishes while only the content of the last node
 * changes, so resolving the tree must not walk the whole message store on
 * every tick. A cache hit is O(1) when the store reference and active leaf are
 * unchanged. When the store is a new list, the cache compares a structural
 * shape (ids, parents, roles, creation times) and, if only content/status
 * changed, reuses the path order and branch metadata while reading the current
 * nodes from the new list. Anything structurally different recomputes both.
 */
internal class ChatTreeCache {

    private data class NodeShape(
        val id: String,
        val parentId: String?,
        val role: Role,
        val createdAt: Long,
    )

    private var hasEntry = false
    private var lastAll: List<MessageNode>? = null
    private var lastLeaf: String? = null
    private var shape: List<NodeShape> = emptyList()
    private var pathIds: List<String> = emptyList()
    private var path: List<MessageNode> = emptyList()
    private var branches: Map<String, BranchInfo> = emptyMap()

    fun resolve(allMessages: List<MessageNode>, activeLeafId: String?): ChatPathSnapshot {
        if (hasEntry && lastAll === allMessages && lastLeaf == activeLeafId) {
            return ChatPathSnapshot(path, branches, reused = true)
        }
        if (hasEntry && lastLeaf == activeLeafId && sameShape(allMessages)) {
            val byId = HashMap<String, MessageNode>(allMessages.size * 2)
            for (node in allMessages) byId.putIfAbsent(node.id, node)
            val refreshed = ArrayList<MessageNode>(pathIds.size)
            for (id in pathIds) {
                val node = byId[id]
                if (node == null) break
                refreshed.add(node)
            }
            if (refreshed.size == pathIds.size) {
                lastAll = allMessages
                path = refreshed
                return ChatPathSnapshot(refreshed, branches, reused = true)
            }
        }
        val computedPath = ConversationTree.activePath(allMessages, activeLeafId)
        val computedBranches = ChatBranches.compute(allMessages, computedPath)
        lastAll = allMessages
        lastLeaf = activeLeafId
        shape = allMessages.map { NodeShape(it.id, it.parentId, it.role, it.createdAt) }
        pathIds = computedPath.map { it.id }
        path = computedPath
        branches = computedBranches
        hasEntry = true
        return ChatPathSnapshot(computedPath, computedBranches, reused = false)
    }

    private fun sameShape(allMessages: List<MessageNode>): Boolean {
        if (shape.size != allMessages.size) return false
        for (index in allMessages.indices) {
            val node = allMessages[index]
            val cached = shape[index]
            if (cached.id != node.id ||
                cached.parentId != node.parentId ||
                cached.role != node.role ||
                cached.createdAt != node.createdAt
            ) {
                return false
            }
        }
        return true
    }
}
