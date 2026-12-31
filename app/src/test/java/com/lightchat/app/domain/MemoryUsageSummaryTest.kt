package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MemoryStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MemoryUsageSummaryTest {
    @Test
    fun emptyListProducesZeroSummary() {
        assertEquals(MemoryUsageSummary(), MemoryUsageSummary.from(emptyList()))
    }

    @Test
    fun countsStatusesScopesSensitivitySourcesAndAccess() {
        val memories = listOf(
            MemoryItem(
                id = "m1",
                scope = MemoryScope.GLOBAL,
                status = MemoryStatus.ACTIVE,
                sensitivity = MemorySensitivity.NORMAL,
                sources = listOf(MemorySource("c1", "msg1")),
                lastAccessedAt = 500L,
                version = 3,
            ),
            MemoryItem(
                id = "m2",
                scope = MemoryScope.ASSISTANT,
                scopeId = "p1",
                status = MemoryStatus.ARCHIVED,
                sensitivity = MemorySensitivity.PERSONAL,
                lastAccessedAt = 900L,
                version = 2,
            ),
            MemoryItem(
                id = "m3",
                scope = MemoryScope.CONVERSATION,
                scopeId = "c2",
                status = MemoryStatus.SUPERSEDED,
                sensitivity = MemorySensitivity.SENSITIVE,
                version = 4,
            ),
            MemoryItem(
                id = "m4",
                scope = MemoryScope.GLOBAL,
                status = MemoryStatus.PENDING_REVIEW,
                sensitivity = MemorySensitivity.NORMAL,
                version = 1,
            ),
        )
        val summary = MemoryUsageSummary.from(memories)
        assertEquals(4, summary.total)
        assertEquals(1, summary.active)
        assertEquals(1, summary.archived)
        assertEquals(1, summary.superseded)
        assertEquals(1, summary.pendingReview)
        assertEquals(2, summary.global)
        assertEquals(1, summary.assistant)
        assertEquals(1, summary.conversation)
        assertEquals(2, summary.normalSensitivity)
        assertEquals(1, summary.personal)
        assertEquals(1, summary.sensitive)
        assertEquals(1, summary.withSources)
        assertEquals(2, summary.retrieved)
        assertEquals(900L, summary.lastRetrievedAt)
        assertEquals(10, summary.totalVersions)
    }

    @Test
    fun noRetrievalLeavesLastAccessNull() {
        val summary = MemoryUsageSummary.from(
            listOf(MemoryItem(id = "m1", category = MemoryCategory.FACT, version = 1)),
        )
        assertEquals(0, summary.retrieved)
        assertNull(summary.lastRetrievedAt)
    }
}
