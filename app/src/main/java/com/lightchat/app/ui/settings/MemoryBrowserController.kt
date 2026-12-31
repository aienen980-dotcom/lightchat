package com.lightchat.app.ui.settings

import com.lightchat.app.data.MemoryPage
import com.lightchat.app.data.MemoryPageCursor
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.model.MemoryItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Only the current page's full records are retained, not the preceding pages. */
internal data class MemoryBrowserState(
    val filter: MemoryPageFilter = MemoryPageFilter(),
    val items: List<MemoryItem> = emptyList(),
    val pageNumber: Int = 1,
    val loading: Boolean = true,
    val failed: Boolean = false,
    val canPrevious: Boolean = false,
    val canNext: Boolean = false,
)

/** Main-dispatcher owner of cancellable, debounced, generation-checked page loads. */
internal class MemoryBrowserController(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 240,
    private val loader: suspend (MemoryPageFilter, MemoryPageCursor?) -> MemoryPage,
) {
    private data class Request(
        val filter: MemoryPageFilter,
        val start: MemoryPageCursor? = null,
        val previousStarts: List<MemoryPageCursor?> = emptyList(),
        val reset: Boolean = false,
    )

    private val _state = MutableStateFlow(MemoryBrowserState())
    val state: StateFlow<MemoryBrowserState> = _state.asStateFlow()
    private var initialized = false
    private var displayed = Request(state.value.filter)
    private var nextCursor: MemoryPageCursor? = null
    private var failedRequest: Request? = null
    private var generation = 0L
    private var queryJob: Job? = null

    fun setFilter(filter: MemoryPageFilter, debounce: Boolean = false) {
        if (initialized && state.value.filter == filter) return
        initialized = true
        request(Request(filter, reset = true), debounce)
    }

    fun refresh() {
        initialized = true
        request(Request(state.value.filter, reset = true))
    }

    fun next() {
        val next = nextCursor ?: return
        if (state.value.loading || state.value.failed) return
        request(Request(displayed.filter, next, displayed.previousStarts + listOf(displayed.start)))
    }

    fun previous() {
        if (state.value.loading || state.value.failed) return
        val previous = displayed.previousStarts
        if (previous.isEmpty()) return
        request(Request(displayed.filter, previous.last(), previous.dropLast(1)))
    }

    fun retry() {
        val failed = failedRequest ?: return
        if (!state.value.loading) request(failed)
    }

    private fun request(initial: Request, debounce: Boolean = false) {
        val ticket = ++generation
        queryJob?.cancel()
        failedRequest = null
        if (initial.reset) {
            nextCursor = null
            displayed = initial
            _state.value = MemoryBrowserState(filter = initial.filter, loading = true)
        } else {
            _state.value = state.value.copy(loading = true, failed = false)
        }
        queryJob = scope.launch {
            var request = initial
            try {
                if (debounce) delay(debounceMs)
                var page = loader(request.filter, request.start)
                if (ticket != generation) return@launch
                // Data may have changed outside this page while it was visible.
                // A non-first empty page is not a valid terminal screen: restart.
                if (page.items.isEmpty() && request.start != null) {
                    request = Request(initial.filter, reset = true)
                    page = loader(request.filter, null)
                    if (ticket != generation) return@launch
                }
                displayed = request
                nextCursor = page.nextCursor
                _state.value = MemoryBrowserState(
                    filter = request.filter,
                    items = page.items.toList(),
                    pageNumber = request.previousStarts.size + 1,
                    loading = false,
                    canPrevious = request.previousStarts.isNotEmpty(),
                    canNext = nextCursor != null,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (ticket == generation) {
                    failedRequest = request
                    _state.value = state.value.copy(loading = false, failed = true)
                }
            }
        }
    }
}
