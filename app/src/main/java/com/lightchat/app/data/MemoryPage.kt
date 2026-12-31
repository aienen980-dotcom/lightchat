package com.lightchat.app.data

import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemoryStatus

/** Memory-manager display orders. Pinned entries always come first. */
enum class MemoryPageOrder { RECENT, OLDEST }

/** Search over the stored normalized content and the currently localized scope/category names. */
data class MemoryPageFilter(
    val query: String = "",
    val scope: MemoryScope? = null,
    val status: MemoryStatus? = null,
    val order: MemoryPageOrder = MemoryPageOrder.RECENT,
    val matchingScopes: Set<MemoryScope> = emptySet(),
    val matchingCategories: Set<MemoryCategory> = emptySet(),
) {
    companion object {
        fun fromLabels(
            rawQuery: String,
            scope: MemoryScope?,
            status: MemoryStatus?,
            order: MemoryPageOrder,
            scopeLabels: Map<MemoryScope, String>,
            categoryLabels: Map<MemoryCategory, String>,
        ): MemoryPageFilter {
            val query = MemoryPolicy.normalizeForSearch(rawQuery)
            return MemoryPageFilter(
                query = query,
                scope = scope,
                status = status,
                order = order,
                matchingScopes = if (query.isEmpty()) emptySet() else scopeLabels
                    .filterValues { MemoryPolicy.normalizeForSearch(it).contains(query) }.keys.toSet(),
                matchingCategories = if (query.isEmpty()) emptySet() else categoryLabels
                    .filterValues { MemoryPolicy.normalizeForSearch(it).contains(query) }.keys.toSet(),
            )
        }
    }
}

/** Last returned row's complete, deterministic sort key; valid only for the same filter/order. */
data class MemoryPageCursor(val pinned: Boolean, val updatedAt: Long, val id: String) {
    companion object {
        fun fromItem(item: MemoryItem) = MemoryPageCursor(item.pinned, item.updatedAt, item.id)
    }
}

data class MemoryPage(val items: List<MemoryItem>, val nextCursor: MemoryPageCursor?) {
    companion object {
        const val DEFAULT_SIZE = 50
        const val MAX_SIZE = 100

        /** A query fetches one extra row to distinguish a full last page from another page. */
        fun fromScanned(scanned: List<MemoryItem>, size: Int): MemoryPage {
            require(size in 1..MAX_SIZE)
            val items = scanned.take(size)
            val next = if (scanned.size > size) MemoryPageCursor.fromItem(items.last()) else null
            return MemoryPage(items, next)
        }
    }
}
