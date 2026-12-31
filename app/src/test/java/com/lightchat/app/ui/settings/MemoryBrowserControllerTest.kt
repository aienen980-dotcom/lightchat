package com.lightchat.app.ui.settings

import com.lightchat.app.data.MemoryPage
import com.lightchat.app.data.MemoryPageCursor
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryBrowserControllerTest {
    private val a = MemoryItem(id = "a", updatedAt = 9)
    private val b = MemoryItem(id = "b", updatedAt = 8)
    private val cursor = MemoryPageCursor(false, 9, "a")
    private val filter = MemoryPageFilter()

    @Test fun nextAndPreviousUseCursorAndKeepOnlyCurrentPage() = runTest {
        val requested = ArrayList<MemoryPageCursor?>()
        val controller = MemoryBrowserController(backgroundScope, loader = { _, after ->
            requested += after
            if (after == null) MemoryPage(listOf(a), cursor) else MemoryPage(listOf(b), null)
        })
        controller.setFilter(filter)
        runCurrent()
        assertEquals(listOf(a), controller.state.value.items)
        assertEquals(1, controller.state.value.pageNumber)
        assertTrue(controller.state.value.canNext)
        controller.next()
        runCurrent()
        assertEquals(listOf(b), controller.state.value.items)
        assertEquals(2, controller.state.value.pageNumber)
        assertTrue(controller.state.value.canPrevious)
        assertFalse(controller.state.value.canNext)
        controller.previous()
        runCurrent()
        assertEquals(listOf(a), controller.state.value.items)
        assertEquals(listOf(null, cursor, null), requested)
    }

    @Test fun rapidTypingDebouncesIntermediateQueries() = runTest {
        val queries = ArrayList<String>()
        val controller = MemoryBrowserController(backgroundScope, debounceMs = 240, loader = { spec, _ ->
            queries += spec.query
            MemoryPage(listOf(b.copy(content = spec.query)), null)
        })
        controller.setFilter(MemoryPageFilter(query = "n"), debounce = true)
        advanceTimeBy(100)
        controller.setFilter(MemoryPageFilter(query = "new"), debounce = true)
        advanceTimeBy(240)
        runCurrent()
        assertEquals(listOf("new"), queries)
        assertEquals("new", controller.state.value.items.single().content)
    }

    @Test fun lateNonCooperativeQueryCannotOverwriteLatest() = runTest {
        val old = CompletableDeferred<MemoryPage>()
        val controller = MemoryBrowserController(backgroundScope, loader = { spec, _ ->
            if (spec.query == "old") withContext(NonCancellable) { old.await() }
            else MemoryPage(listOf(b.copy(content = spec.query)), null)
        })
        controller.setFilter(MemoryPageFilter(query = "old"))
        runCurrent()
        controller.setFilter(MemoryPageFilter(query = "new"))
        runCurrent()
        assertEquals("new", controller.state.value.items.single().content)
        old.complete(MemoryPage(listOf(a.copy(content = "old")), null))
        runCurrent()
        assertEquals("new", controller.state.value.items.single().content)
        assertFalse(controller.state.value.loading)
    }

    @Test fun rebindingSameFilterAfterRecreationKeepsCurrentPage() = runTest {
        val requested = ArrayList<MemoryPageCursor?>()
        val controller = MemoryBrowserController(backgroundScope, loader = { _, after ->
            requested += after
            if (after == null) MemoryPage(listOf(a), cursor) else MemoryPage(listOf(b), null)
        })
        controller.setFilter(filter)
        runCurrent()
        controller.next()
        runCurrent()
        controller.setFilter(filter)
        runCurrent()
        assertEquals(listOf(null, cursor), requested)
        assertEquals(2, controller.state.value.pageNumber)
        assertEquals(listOf(b), controller.state.value.items)
    }

    @Test fun pageFailureRetainsPreviousDataAndRetryUsesSameCursor() = runTest {
        var fail = true
        val requests = ArrayList<MemoryPageCursor?>()
        val controller = MemoryBrowserController(backgroundScope, loader = { _, after ->
            requests += after
            when {
                after == null -> MemoryPage(listOf(a), cursor)
                fail -> throw IllegalStateException("query failed")
                else -> MemoryPage(listOf(b), null)
            }
        })
        controller.setFilter(filter)
        runCurrent()
        controller.next()
        runCurrent()
        assertEquals(listOf(a), controller.state.value.items)
        assertTrue(controller.state.value.failed)
        assertFalse(controller.state.value.loading)
        assertEquals(1, controller.state.value.pageNumber)
        fail = false
        controller.retry()
        runCurrent()
        assertEquals(listOf(b), controller.state.value.items)
        assertFalse(controller.state.value.failed)
        assertEquals(2, controller.state.value.pageNumber)
        assertEquals(listOf(null, cursor, cursor), requests)
    }

    @Test fun refreshAfterMutationResetsCursorButPreservesFilter() = runTest {
        val wanted = MemoryPageFilter(scope = MemoryScope.CONVERSATION, query = "note")
        val requests = ArrayList<Pair<MemoryPageFilter, MemoryPageCursor?>>()
        val controller = MemoryBrowserController(backgroundScope, loader = { spec, after ->
            requests += spec to after
            if (after == null) MemoryPage(listOf(a), cursor) else MemoryPage(listOf(b), null)
        })
        controller.setFilter(wanted)
        runCurrent()
        controller.next()
        runCurrent()
        controller.refresh()
        runCurrent()
        assertEquals(1, controller.state.value.pageNumber)
        assertEquals(listOf(a), controller.state.value.items)
        assertEquals(listOf(wanted to null, wanted to cursor, wanted to null), requests)
        assertFalse(controller.state.value.canPrevious)
    }

    @Test fun externalDeletionOfLastPageFallsBackToFirstPage() = runTest {
        var first = true
        val requests = ArrayList<MemoryPageCursor?>()
        val controller = MemoryBrowserController(backgroundScope, loader = { _, after ->
            requests += after
            if (after == null) {
                if (first) {
                    first = false
                    MemoryPage(listOf(a), cursor)
                } else MemoryPage(listOf(a), null)
            } else MemoryPage(emptyList(), null)
        })
        controller.setFilter(filter)
        runCurrent()
        controller.next()
        runCurrent()
        assertEquals(listOf(null, cursor, null), requests)
        assertEquals(1, controller.state.value.pageNumber)
        assertEquals(listOf(a), controller.state.value.items)
        assertFalse(controller.state.value.failed)
    }
}
