package com.lightchat.app.domain

import com.lightchat.app.model.MemoryBudget
import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryBudgetTest {
    @Test
    fun `defaults match retrieval limits`() {
        assertEquals(6, MemoryBudget.DEFAULT.maxItems)
        assertEquals(700, MemoryBudget.DEFAULT.maxTokens)
        assertEquals(MemoryBudget.DEFAULT, MemoryBudget().clamped())
    }

    @Test
    fun `clamping keeps budgets inside supported ranges`() {
        assertEquals(MemoryBudget(1, 100), MemoryBudget(0, -5).clamped())
        assertEquals(MemoryBudget(20, 4000), MemoryBudget(99, 99_999).clamped())
        assertEquals(MemoryBudget(3, 250), MemoryBudget(3, 250).clamped())
    }
}
