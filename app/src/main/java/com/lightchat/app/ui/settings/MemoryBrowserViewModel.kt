package com.lightchat.app.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.data.MemoryPageOrder
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemoryStatus

/** Retains current page across rotation; restores the search/filter (not stale cursors) after process death. */
internal class MemoryBrowserViewModel(
    application: Application,
    private val saved: SavedStateHandle,
) : AndroidViewModel(application) {
    private val repository = (application as LightChatApp).container.memories
    private val browser = MemoryBrowserController(viewModelScope, loader = { filter, after ->
        repository.page(filter, after)
    })
    val state = browser.state

    val rawQuery: String get() = saved.get<String>(QUERY).orEmpty()
    val selectedScope: MemoryScope? get() = enumValueOrNull<MemoryScope>(saved.get<String>(SCOPE))
    val selectedStatus: MemoryStatus? get() = enumValueOrNull<MemoryStatus>(saved.get<String>(STATUS))
    val selectedOrder: MemoryPageOrder get() = enumValueOrNull<MemoryPageOrder>(saved.get<String>(ORDER))
        ?: MemoryPageOrder.RECENT

    fun browse(
        rawQuery: String,
        scope: MemoryScope?,
        status: MemoryStatus?,
        order: MemoryPageOrder,
        scopeLabels: Map<MemoryScope, String>,
        categoryLabels: Map<MemoryCategory, String>,
        debounce: Boolean = false,
    ) {
        saved[QUERY] = rawQuery
        saved[SCOPE] = scope?.name
        saved[STATUS] = status?.name
        saved[ORDER] = order.name
        browser.setFilter(
            MemoryPageFilter.fromLabels(rawQuery, scope, status, order, scopeLabels, categoryLabels),
            debounce,
        )
    }

    fun refresh() = browser.refresh()
    fun next() = browser.next()
    fun previous() = browser.previous()
    fun retry() = browser.retry()

    private inline fun <reified T : Enum<T>> enumValueOrNull(name: String?): T? =
        enumValues<T>().firstOrNull { it.name == name }

    private companion object {
        const val QUERY = "memory_browser_query"
        const val SCOPE = "memory_browser_scope"
        const val STATUS = "memory_browser_status"
        const val ORDER = "memory_browser_order"
    }
}
