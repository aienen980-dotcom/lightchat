package com.lightchat.app.data.db

import com.lightchat.app.data.MemoryPage
import com.lightchat.app.data.MemoryPageCursor
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.data.MemoryPageOrder
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemoryStatus
import org.junit.Assert.*
import org.junit.Test

class MemoryPageQueryTest {
    @Test fun searchTextIsNormalizedAndMatchedAgainstLocalizedLabels() {
        val filter = MemoryPageFilter.fromLabels(
            rawQuery = "  偏好  ",
            scope = null,
            status = MemoryStatus.ACTIVE,
            order = MemoryPageOrder.RECENT,
            scopeLabels = mapOf(MemoryScope.GLOBAL to "全局", MemoryScope.CONVERSATION to "会话"),
            categoryLabels = mapOf(MemoryCategory.FACT to "事实", MemoryCategory.PREFERENCE to "偏好"),
        )
        assertEquals("偏好", filter.query)
        assertEquals(setOf(MemoryCategory.PREFERENCE), filter.matchingCategories)
        assertTrue(filter.matchingScopes.isEmpty())
        val sql = MemoryPageQuery.memories(filter, null, 50)
        assertTrue(sql.sql.contains("instr(normalized_content, ?) > 0"))
        assertEquals(listOf("ACTIVE", "偏好", "PREFERENCE", "51"), sql.args)
        assertFalse(sql.sql.contains("偏好"))
    }

    @Test fun percentUnderscoreAndQuotesStayLiteralBoundText() {
        val query = "%_x' OR 1=1 --"
        val statement = MemoryPageQuery.memories(
            MemoryPageFilter(query = query), null, 20,
        )
        assertEquals(listOf(query, "21"), statement.args)
        assertFalse(statement.sql.contains(query))
        assertFalse(statement.sql.contains(" LIKE "))
    }

    @Test fun keysetCursorUsesPinnedTimeAndIdAndReversesOnlyTimeForOldest() {
        val cursor = MemoryPageCursor(pinned = true, updatedAt = 44L, id = "b")
        val recent = MemoryPageQuery.memories(
            MemoryPageFilter(scope = MemoryScope.GLOBAL), cursor, 10,
        )
        assertTrue(recent.sql.contains("pinned < ?"))
        assertTrue(recent.sql.contains("updated_at < ?"))
        assertTrue(recent.sql.contains("id > ?"))
        assertTrue(recent.sql.contains("ORDER BY pinned DESC, updated_at DESC, id ASC"))
        assertEquals(listOf("GLOBAL", "1", "1", "44", "44", "b", "11"), recent.args)
        val oldest = MemoryPageQuery.memories(MemoryPageFilter(order = MemoryPageOrder.OLDEST), cursor, 10)
        assertTrue(oldest.sql.contains("updated_at > ?"))
        assertTrue(oldest.sql.contains("ORDER BY pinned DESC, updated_at ASC, id ASC"))
        assertEquals(listOf("1", "1", "44", "44", "b", "11"), oldest.args)
    }

    @Test fun nextCursorUsesLastShownItemNotOverscanProbe() {
        val first = MemoryItem(id = "a", pinned = true, updatedAt = 99L)
        val second = MemoryItem(id = "b", pinned = true, updatedAt = 99L)
        val probe = MemoryItem(id = "c", updatedAt = 100L)
        val page = MemoryPage.fromScanned(listOf(first, second, probe), 2)
        assertEquals(listOf(first, second), page.items)
        assertEquals(MemoryPageCursor(true, 99L, "b"), page.nextCursor)
        assertNull(MemoryPage.fromScanned(listOf(first, second), 2).nextCursor)
        assertNull(MemoryPage.fromScanned(emptyList(), 2).nextCursor)
    }

    @Test fun sourcesQueryBindsOnlyPageIds() {
        val statement = MemoryPageQuery.sources(listOf("id-1", "id-2'"))
        assertEquals(listOf("id-1", "id-2'"), statement.args)
        assertTrue(statement.sql.contains("memory_id IN (?, ?)"))
        assertFalse(statement.sql.contains("id-2'"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnboundedLimit() {
        MemoryPageQuery.memories(MemoryPageFilter(), null, 10_000)
    }
}
