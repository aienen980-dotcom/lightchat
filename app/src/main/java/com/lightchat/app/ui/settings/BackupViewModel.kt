package com.lightchat.app.ui.settings

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.backup.BackupBusyException
import com.lightchat.app.data.backup.BackupCodec
import com.lightchat.app.data.backup.BackupConflictException
import com.lightchat.app.data.backup.BackupDocument
import com.lightchat.app.data.backup.BackupFormatException
import com.lightchat.app.data.backup.BackupReopenRequired
import com.lightchat.app.data.backup.BackupRestoreException
import com.lightchat.app.data.backup.RestoreMode
import com.lightchat.app.data.backup.RestorePlan
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BackupUiState(
    val busy: Boolean = false,
    val document: BackupDocument? = null,
    val fileName: String? = null,
    val mode: RestoreMode = RestoreMode.MERGE,
    val preview: RestorePlan? = null,
    val notice: String? = null,
    val noticeIsError: Boolean = false,
    val restoreCompleted: Boolean = false,
    val restoreOutcomeUnknown: Boolean = false,
)

/**
 * Drives export file creation, file preview and restore. The validated
 * document stays in memory until restore or the screen closes; it is never
 * written into the database before the user confirms.
 */
class BackupViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as LightChatApp
    private val container get() = app.container

    private val _state = MutableStateFlow(BackupUiState())
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    fun exportBackup(uri: Uri) {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, notice = null, noticeIsError = false) }
            try {
                withContext(Dispatchers.IO) {
                    val json = container.backup.exportJson()
                    val output = app.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("The selected file could not be opened.")
                    output.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_export_success),
                        noticeIsError = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(
                            R.string.backup_export_failed,
                            e.message?.takeIf { message -> message.isNotBlank() } ?: "unknown error",
                        ),
                        noticeIsError = true,
                    )
                }
            }
        }
    }

    fun selectBackupFile(uri: Uri) {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update {
                it.copy(
                    busy = true,
                    document = null,
                    preview = null,
                    fileName = null,
                    notice = null,
                    noticeIsError = false,
                )
            }
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val name = displayName(uri)
                    val text = readBoundedText(uri)
                    val document = container.backup.prepareDocument(text)
                    name to document
                }
                _state.update {
                    it.copy(
                        busy = false,
                        fileName = loaded.first,
                        document = loaded.second,
                        preview = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackupFormatException) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_invalid, detail(e)),
                        noticeIsError = true,
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_read_failed, detail(e)),
                        noticeIsError = true,
                    )
                }
            }
        }
    }

    fun setMode(mode: RestoreMode) {
        if (_state.value.busy) return
        _state.update { it.copy(mode = mode, preview = null, notice = null) }
    }

    fun previewRestore() {
        if (_state.value.busy) return
        val document = _state.value.document ?: return
        val mode = _state.value.mode
        viewModelScope.launch {
            _state.update { it.copy(busy = true, preview = null, notice = null) }
            try {
                val plan = container.backup.plan(document, mode)
                _state.update { it.copy(busy = false, preview = plan, notice = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_invalid, detail(e)),
                        noticeIsError = true,
                    )
                }
            }
        }
    }

    fun restore() {
        val current = _state.value
        if (current.busy) return
        val document = current.document ?: return
        val preview = current.preview ?: return
        if (!preview.canApply) return
        val mode = preview.mode
        viewModelScope.launch {
            _state.update { it.copy(busy = true, notice = null, noticeIsError = false) }
            try {
                container.backup.restore(document, mode)
                _state.update {
                    it.copy(
                        busy = false,
                        restoreCompleted = true,
                        notice = app.getString(R.string.backup_restore_success),
                        noticeIsError = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: BackupReopenRequired) {
                _state.update { it.copy(
                    busy = false, restoreOutcomeUnknown = true,
                    notice = app.getString(R.string.backup_restore_outcome_unknown), noticeIsError = true,
                ) }
            } catch (_: BackupBusyException) {
                // Preserve the validated preview so the user can retry without reparsing.
                _state.update { it.copy(
                    busy = false, notice = app.getString(R.string.backup_chat_work_active), noticeIsError = true,
                ) }
            } catch (e: BackupConflictException) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_preview_conflicts),
                        noticeIsError = true,
                        preview = null,
                    )
                }
            } catch (e: BackupFormatException) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_invalid, detail(e)),
                        noticeIsError = true,
                    )
                }
            } catch (e: BackupRestoreException) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_restore_failed, detail(e)),
                        noticeIsError = true,
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        busy = false,
                        notice = app.getString(R.string.backup_restore_failed, detail(e)),
                        noticeIsError = true,
                    )
                }
            }
        }
    }

    private fun detail(e: Exception): String =
        e.message?.takeIf { it.isNotBlank() } ?: "unknown error"

    private fun readBoundedText(uri: Uri): String {
        val input = app.contentResolver.openInputStream(uri)
            ?: throw IOException("The selected file could not be opened.")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > BackupCodec.MAX_BACKUP_BYTES) {
                    throw BackupFormatException(
                        "The backup file is larger than ${BackupCodec.MAX_BACKUP_BYTES / (1024 * 1024)} MB.",
                    )
                }
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun displayName(uri: Uri): String {
        return try {
            app.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            } ?: "backup.json"
        } catch (_: Exception) {
            "backup.json"
        }
    }
}
