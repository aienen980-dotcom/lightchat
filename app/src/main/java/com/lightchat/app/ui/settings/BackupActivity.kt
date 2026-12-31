package com.lightchat.app.ui.settings

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.backup.RestoreMode
import com.lightchat.app.model.ThemeMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import com.lightchat.app.ui.PressAlertDialogBuilder

/**
 * Backup & restore screen. Export never includes credentials; restore previews
 * a merge or an explicit destructive overwrite before asking for confirmation.
 */
class BackupActivity : AppCompatActivity() {
    private lateinit var root: View
    private lateinit var exportButton: Button
    private lateinit var chooseButton: Button
    private lateinit var previewButton: Button
    private lateinit var restoreButton: Button
    private lateinit var fileValue: TextView
    private lateinit var modeDescription: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var modeMerge: RadioButton
    private lateinit var modeOverwrite: RadioButton
    private lateinit var previewCard: View
    private lateinit var previewSummary: TextView
    private lateinit var previewSettings: TextView
    private lateinit var previewCredentials: TextView
    private lateinit var previewConflicts: TextView
    private lateinit var overwriteWarning: TextView
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView

    private val viewModel: BackupViewModel by viewModels()
    private var suppressModeCallback = false
    private var completionDialogShown = false

    private val createBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) viewModel.exportBackup(uri)
    }

    private val openBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.selectBackupFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        setContentView(R.layout.activity_backup)

        root = findViewById(R.id.backupRoot)
        exportButton = findViewById(R.id.backupExportButton)
        chooseButton = findViewById(R.id.backupChooseButton)
        previewButton = findViewById(R.id.backupPreviewButton)
        restoreButton = findViewById(R.id.backupRestoreButton)
        fileValue = findViewById(R.id.backupFileValue)
        modeDescription = findViewById(R.id.backupModeDescription)
        modeGroup = findViewById(R.id.backupModeGroup)
        modeMerge = findViewById(R.id.backupModeMerge)
        modeOverwrite = findViewById(R.id.backupModeOverwrite)
        previewCard = findViewById(R.id.backupPreviewCard)
        previewSummary = findViewById(R.id.backupPreviewSummary)
        previewSettings = findViewById(R.id.backupPreviewSettings)
        previewCredentials = findViewById(R.id.backupPreviewCredentials)
        previewConflicts = findViewById(R.id.backupPreviewConflicts)
        overwriteWarning = findViewById(R.id.backupOverwriteWarning)
        progress = findViewById(R.id.backupProgress)
        status = findViewById(R.id.backupStatus)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) applyInsets()
        findViewById<ImageButton>(R.id.backupBack).setOnClickListener { finish() }
        exportButton.setOnClickListener { beginExport() }
        chooseButton.setOnClickListener { openBackup.launch(arrayOf("application/json", "text/plain", "*/*")) }
        previewButton.setOnClickListener { viewModel.previewRestore() }
        restoreButton.setOnClickListener { confirmRestore() }
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (suppressModeCallback) return@setOnCheckedChangeListener
            viewModel.setMode(
                if (checkedId == R.id.backupModeOverwrite) RestoreMode.OVERWRITE else RestoreMode.MERGE,
            )
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    private fun beginExport() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        createBackup.launch("lightchat-backup-$stamp.json")
    }

    private fun confirmRestore() {
        val state = viewModel.state.value
        val preview = state.preview ?: return
        if (state.busy || !preview.canApply) return
        val overwrite = preview.mode == RestoreMode.OVERWRITE
        val message = if (overwrite) {
            getString(R.string.backup_confirm_overwrite)
        } else {
            getString(
                R.string.backup_confirm_merge,
                preview.conversationsAdded,
                preview.messagesAdded,
                preview.memoriesAdded,
            )
        }
        PressAlertDialogBuilder(this)
            .setTitle(R.string.backup_confirm_title)
            .setMessage(message)
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(
                if (overwrite) {
                    R.string.backup_confirm_overwrite_action
                } else {
                    R.string.backup_confirm_merge_action
                },
            ) { _, _ -> viewModel.restore() }
            .show()
    }

    private fun render(state: BackupUiState) {
        val busy = state.busy
        exportButton.isEnabled = !busy
        chooseButton.isEnabled = !busy
        modeMerge.isEnabled = !busy
        modeOverwrite.isEnabled = !busy
        previewButton.isEnabled = !busy && state.document != null

        suppressModeCallback = true
        val wantedId = if (state.mode == RestoreMode.OVERWRITE) {
            R.id.backupModeOverwrite
        } else {
            R.id.backupModeMerge
        }
        if (modeGroup.checkedRadioButtonId != wantedId) modeGroup.check(wantedId)
        suppressModeCallback = false
        modeDescription.setText(
            if (state.mode == RestoreMode.OVERWRITE) {
                R.string.backup_mode_overwrite_desc
            } else {
                R.string.backup_mode_merge_desc
            },
        )

        fileValue.text = state.fileName ?: getString(R.string.backup_no_file)
        fileValue.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.document != null) R.color.lc_text else R.color.lc_text_secondary,
            ),
        )

        progress.visibility = if (busy) View.VISIBLE else View.GONE
        val plan = state.preview
        previewCard.visibility = if (plan != null) View.VISIBLE else View.GONE
        restoreButton.visibility = if (plan != null) View.VISIBLE else View.GONE
        if (plan != null) {
            previewSummary.text = getString(
                R.string.backup_preview_summary,
                plan.profilesAdded,
                plan.modelsAdded,
                plan.conversationsAdded,
                plan.messagesAdded,
                plan.memoriesAdded,
                plan.profilesSkipped,
                plan.modelsSkipped,
                plan.conversationsSkipped,
                plan.messagesSkipped,
                plan.memoriesSkipped,
            )
            if (plan.protectedMemoryIds.isNotEmpty()) {
                previewSummary.append("\n" + getString(R.string.backup_preview_protected, plan.protectedMemoryIds.size))
            }
            if (plan.missingSourceMemoryIds.isNotEmpty()) {
                previewSummary.append("\n" + getString(R.string.backup_preview_missing_sources, plan.missingSourceMemoryIds.size))
            }
            previewSettings.setText(
                if (plan.settingsReplaced) {
                    R.string.backup_preview_settings_replaced
                } else {
                    R.string.backup_preview_settings_kept
                },
            )
            previewCredentials.setText(
                if (plan.destructive) {
                    R.string.backup_preview_credentials_overwrite
                } else {
                    R.string.backup_preview_credentials_merge
                },
            )
            previewConflicts.visibility =
                if (plan.messageConflicts.isNotEmpty()) View.VISIBLE else View.GONE
            overwriteWarning.visibility =
                if (plan.destructive) View.VISIBLE else View.GONE
            val overwrite = plan.mode == RestoreMode.OVERWRITE
            restoreButton.setText(
                if (overwrite) R.string.backup_restore_button_overwrite else R.string.backup_restore_button,
            )
            restoreButton.isEnabled = !busy && plan.canApply
        }

        val notice = state.notice
        when {
            notice != null -> {
                status.visibility = View.VISIBLE
                status.text = notice
                status.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (state.noticeIsError) R.color.lc_danger else R.color.lc_text_secondary,
                    ),
                )
            }
            busy -> {
                status.visibility = View.VISIBLE
                status.setText(R.string.backup_in_progress)
                status.setTextColor(ContextCompat.getColor(this, R.color.lc_text_secondary))
            }
            else -> {
                status.visibility = View.GONE
                status.text = ""
            }
        }

        if ((state.restoreCompleted || state.restoreOutcomeUnknown) && !completionDialogShown && !isFinishing && !isDestroyed) {
            completionDialogShown = true
            showRestartDialog(state.restoreOutcomeUnknown)
        }
    }

    private fun showRestartDialog(outcomeUnknown: Boolean) {
        PressAlertDialogBuilder(this)
            .setMessage(if (outcomeUnknown) R.string.backup_restore_outcome_unknown else R.string.backup_restore_success)
            .setCancelable(false)
            .setPositiveButton(R.string.backup_restart_ok) { _, _ -> restartApp() }
            .show()
    }

    private fun restartApp() {
        val preferences = (application as LightChatApp).container.preferences
        AppCompatDelegate.setDefaultNightMode(
            when (preferences.themeMode) {
                ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            },
        )
        // A fresh task drops every in-memory conversation, settings screen and
        // ViewModel so restored rows and preferences are read from storage.
        val intent = android.content.Intent(this, com.lightchat.app.ui.MainActivity::class.java).apply {
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        finish()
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
