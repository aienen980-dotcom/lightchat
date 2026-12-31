package com.lightchat.app.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.domain.MemoryUsageSummary
import com.lightchat.app.domain.UsageStatistics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class UsageStatsUiState(
    val loading: Boolean = true,
    val error: Boolean = false,
    val stats: UsageStatistics = UsageStatistics.aggregate(emptyList()),
    val memory: MemoryUsageSummary = MemoryUsageSummary(),
)

/**
 * Aggregates only usage records and memory metadata when the user opens this screen.
 * Stats are read on demand when the screen opens/retries; nothing runs in the
 * background.
 */
class UsageStatsViewModel(application: Application) : AndroidViewModel(application) {
    private val container get() = (getApplication<LightChatApp>()).container
    private val _state = MutableStateFlow(UsageStatsUiState())
    val state: StateFlow<UsageStatsUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    fun load() {
        if (loadJob?.isActive == true) return
        _state.value = _state.value.copy(loading = true, error = false)
        loadJob = viewModelScope.launch {
            try {
                val (stats, memory) = container.usageReader.load()
                _state.value = UsageStatsUiState(
                    loading = false,
                    error = false,
                    stats = stats,
                    memory = memory,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.value = _state.value.copy(loading = false, error = true)
            }
        }
    }
}
