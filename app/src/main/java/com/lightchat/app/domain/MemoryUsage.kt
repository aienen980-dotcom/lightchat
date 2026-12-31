package com.lightchat.app.domain

import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemoryStatus

/**
 * Read-only aggregate of saved long-term memories shown on the usage
 * statistics screen. Counts are derived from already-loaded items; nothing is
 * estimated and no memory content is exposed.
 */
data class MemoryUsageSummary(
    val total: Int = 0,
    val active: Int = 0,
    val archived: Int = 0,
    val superseded: Int = 0,
    val pendingReview: Int = 0,
    val global: Int = 0,
    val assistant: Int = 0,
    val conversation: Int = 0,
    val normalSensitivity: Int = 0,
    val personal: Int = 0,
    val sensitive: Int = 0,
    val withSources: Int = 0,
    val retrieved: Int = 0,
    val lastRetrievedAt: Long? = null,
    val totalVersions: Int = 0,
) {
    companion object {
        fun from(memories: List<MemoryItem>): MemoryUsageSummary {
            var active = 0
            var archived = 0
            var superseded = 0
            var pendingReview = 0
            var global = 0
            var assistant = 0
            var conversation = 0
            var normal = 0
            var personal = 0
            var sensitive = 0
            var withSources = 0
            var retrieved = 0
            var lastRetrievedAt: Long? = null
            var totalVersions = 0
            for (memory in memories) {
                when (memory.status) {
                    MemoryStatus.ACTIVE -> active++
                    MemoryStatus.ARCHIVED -> archived++
                    MemoryStatus.SUPERSEDED -> superseded++
                    MemoryStatus.PENDING_REVIEW -> pendingReview++
                    MemoryStatus.DELETED -> Unit
                }
                when (memory.scope) {
                    MemoryScope.GLOBAL -> global++
                    MemoryScope.ASSISTANT -> assistant++
                    MemoryScope.CONVERSATION -> conversation++
                }
                when (memory.sensitivity) {
                    MemorySensitivity.NORMAL -> normal++
                    MemorySensitivity.PERSONAL -> personal++
                    MemorySensitivity.SENSITIVE -> sensitive++
                }
                if (memory.sources.isNotEmpty()) withSources++
                val accessed = memory.lastAccessedAt
                if (accessed != null) {
                    retrieved++
                    if (lastRetrievedAt == null || accessed > lastRetrievedAt) {
                        lastRetrievedAt = accessed
                    }
                }
                totalVersions += memory.version.coerceAtLeast(0)
            }
            return MemoryUsageSummary(
                total = memories.size,
                active = active,
                archived = archived,
                superseded = superseded,
                pendingReview = pendingReview,
                global = global,
                assistant = assistant,
                conversation = conversation,
                normalSensitivity = normal,
                personal = personal,
                sensitive = sensitive,
                withSources = withSources,
                retrieved = retrieved,
                lastRetrievedAt = lastRetrievedAt,
                totalVersions = totalVersions,
            )
        }
    }
}
