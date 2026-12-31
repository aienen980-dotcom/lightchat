package com.lightchat.app.ui.settings

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lightchat.app.R
import com.lightchat.app.domain.MemoryUsageSummary
import com.lightchat.app.domain.UsageStatistics
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * Read-only overview of saved token usage, cache hits and client-observed
 * latency, grouped by model. Provider totals and client estimates are shown
 * separately so they are never confused.
 */
class UsageStatsActivity : AppCompatActivity() {
    private lateinit var root: View
    private lateinit var loadingView: View
    private lateinit var errorRow: View
    private lateinit var errorText: TextView
    private lateinit var emptyText: TextView
    private lateinit var content: View
    private lateinit var tokensContainer: LinearLayout
    private lateinit var latencyContainer: LinearLayout
    private lateinit var modelsContainer: LinearLayout
    private lateinit var memoryContainer: LinearLayout
    private lateinit var retryButton: Button

    private val viewModel: UsageStatsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        setContentView(R.layout.activity_usage_stats)

        root = findViewById(R.id.usageStatsRoot)
        loadingView = findViewById(R.id.usageStatsLoading)
        errorRow = findViewById(R.id.usageStatsErrorRow)
        errorText = findViewById(R.id.usageStatsError)
        emptyText = findViewById(R.id.usageStatsEmpty)
        content = findViewById(R.id.usageStatsContent)
        tokensContainer = findViewById(R.id.usageStatsTokens)
        latencyContainer = findViewById(R.id.usageStatsLatency)
        modelsContainer = findViewById(R.id.usageStatsModels)
        memoryContainer = findViewById(R.id.usageStatsMemory)
        retryButton = findViewById(R.id.usageStatsRetry)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) applyInsets()
        findViewById<ImageButton>(R.id.usageStatsBack).setOnClickListener { finish() }
        retryButton.setOnClickListener { viewModel.load() }
        errorText.text = getString(R.string.stats_load_error)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
        viewModel.load()
    }

    private fun render(state: UsageStatsUiState) {
        loadingView.visibility = if (state.loading) View.VISIBLE else View.GONE
        errorRow.visibility = if (!state.loading && state.error) View.VISIBLE else View.GONE
        if (state.loading || state.error) {
            emptyText.visibility = View.GONE
            content.visibility = View.GONE
            return
        }
        if (state.stats.requests == 0 && state.memory.total == 0) {
            emptyText.visibility = View.VISIBLE
            content.visibility = View.GONE
            return
        }
        emptyText.visibility = View.GONE
        content.visibility = View.VISIBLE
        bindStats(state.stats, state.memory)
    }

    private fun bindStats(stats: UsageStatistics, memory: MemoryUsageSummary) {
        tokensContainer.removeAllViews()
        addRow(
            tokensContainer,
            R.string.stats_requests_label,
            getString(
                R.string.stats_requests_value,
                number(stats.requests.toLong()),
                number(stats.providerReportedRequests.toLong()),
                number(stats.estimatedOnlyRequests.toLong()),
            ),
        )
        addRow(tokensContainer, R.string.stats_input_label, number(stats.promptTokens))
        addRow(tokensContainer, R.string.stats_estimated_input_label, number(stats.estimatedPromptTokens))
        addRow(tokensContainer, R.string.stats_output_label, number(stats.completionTokens))
        addRow(tokensContainer, R.string.stats_reasoning_label, number(stats.reasoningTokens))
        addRow(tokensContainer, R.string.stats_total_label, number(stats.totalTokens))
        addRow(
            tokensContainer,
            R.string.stats_cached_label,
            getString(
                R.string.stats_cached_value,
                number(stats.cachedTokens),
                percent(stats.cacheHitPercent),
            ),
        )

        latencyContainer.removeAllViews()
        addRow(
            latencyContainer,
            R.string.stats_avg_ttft_label,
            latencyValue(stats.averageTtftMs, stats.ttftSamples),
        )
        addRow(
            latencyContainer,
            R.string.stats_max_ttft_label,
            if (stats.ttftSamples == 0) {
                getString(R.string.stats_none)
            } else {
                duration(stats.ttftMaxMs)
            },
        )
        addRow(
            latencyContainer,
            R.string.stats_avg_first_byte_label,
            latencyValue(stats.averageFirstByteMs, stats.firstByteSamples),
        )
        addRow(
            latencyContainer,
            R.string.stats_avg_render_label,
            latencyValue(stats.averageRenderMs, stats.renderSamples),
        )

        modelsContainer.removeAllViews()
        for (model in stats.models) {
            val row = layoutInflater.inflate(R.layout.item_stats_model, modelsContainer, false)
            row.findViewById<TextView>(R.id.statsModelName).text = model.model
            row.findViewById<TextView>(R.id.statsModelDetail).text = getString(
                R.string.stats_model_value,
                number(model.requests.toLong()),
                number(model.promptTokens),
                number(model.completionTokens),
                number(model.totalTokens),
            )
            modelsContainer.addView(row)
        }

        memoryContainer.removeAllViews()
        addRow(
            memoryContainer,
            R.string.stats_memory_entries_label,
            getString(
                R.string.stats_memory_entries_value,
                number(memory.total.toLong()),
                number(memory.active.toLong()),
                number(memory.archived.toLong()),
                number(memory.superseded.toLong()),
                number(memory.pendingReview.toLong()),
            ),
        )
        addRow(
            memoryContainer,
            R.string.stats_memory_scopes_label,
            getString(
                R.string.stats_memory_scopes_value,
                number(memory.global.toLong()),
                number(memory.assistant.toLong()),
                number(memory.conversation.toLong()),
            ),
        )
        addRow(
            memoryContainer,
            R.string.stats_memory_safety_label,
            getString(
                R.string.stats_memory_safety_value,
                number(memory.sensitive.toLong()),
                number(memory.personal.toLong()),
                number(memory.withSources.toLong()),
            ),
        )
        addRow(
            memoryContainer,
            R.string.stats_memory_versions_label,
            getString(
                R.string.stats_memory_versions_value,
                number(memory.totalVersions.toLong()),
                number(memory.retrieved.toLong()),
            ),
        )
        addRow(
            memoryContainer,
            R.string.stats_memory_retrieval_label,
            memory.lastRetrievedAt?.let { timestamp ->
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
                    .format(Date(timestamp))
            } ?: getString(R.string.stats_memory_retrieval_never),
        )
    }

    private fun addRow(container: LinearLayout, labelRes: Int, value: String) {
        val row = layoutInflater.inflate(R.layout.item_stats_row, container, false)
        row.findViewById<TextView>(R.id.statsRowLabel).text = getString(labelRes)
        row.findViewById<TextView>(R.id.statsRowValue).text = value
        container.addView(row)
    }

    private fun number(value: Long): String =
        NumberFormat.getIntegerInstance(Locale.getDefault()).format(value)

    private fun percent(value: Double?): String =
        if (value == null) getString(R.string.stats_none) else String.format(
            Locale.getDefault(),
            "%.1f%%",
            value,
        )

    private fun latencyValue(averageMs: Long?, samples: Int): String =
        if (averageMs == null || samples <= 0) {
            getString(R.string.stats_none)
        } else {
            getString(R.string.stats_latency_value, duration(averageMs), samples)
        }

    private fun duration(ms: Long): String =
        if (ms < 1000) {
            getString(R.string.stats_duration_ms, ms)
        } else {
            getString(R.string.stats_duration_seconds, ms / 1000.0)
        }

    private fun applyInsets() {
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = initialLeft + bars.left,
                top = initialTop + bars.top,
                right = initialRight + bars.right,
                bottom = initialBottom + maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }
}
