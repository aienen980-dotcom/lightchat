package com.lightchat.app.ui.settings

import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.AppContainer
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.lightchat.app.ui.PressAlertDialogBuilder

/**
 * Settings: appearance (System/Light/Dark), API profiles (list/add/edit/delete) and an
 * about/privacy section. The profile list is rebuilt from the local store in onResume so
 * edits and deletions made in [ProfileEditActivity] are reflected immediately.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var root: View
    private lateinit var themeValue: TextView
    private lateinit var searchValue: TextView
    private lateinit var profilesContainer: LinearLayout
    private lateinit var profilesEmpty: TextView
    private lateinit var profilesLoading: ProgressBar
    private lateinit var profilesErrorRow: View
    private lateinit var deleteProgressRow: View
    private lateinit var deleteErrorText: TextView
    private lateinit var addProfileButton: Button
    private lateinit var profilesRetryButton: Button
    private lateinit var versionValue: TextView

    private val container by lazy { (application as LightChatApp).container }
    private val viewModel: SettingsViewModel by viewModels()
    private var loadJob: Job? = null
    private var deleteInFlight: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // API 30+ uses edge-to-edge with explicit insets. API 29 relies on the default
        // window fitting plus android:windowSoftInputMode="adjustResize" from the manifest.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        setContentView(R.layout.activity_settings)

        root = findViewById(R.id.settingsRoot)
        themeValue = findViewById(R.id.settingsThemeValue)
        searchValue = findViewById(R.id.settingsSearchValue)
        profilesContainer = findViewById(R.id.settingsProfilesContainer)
        profilesEmpty = findViewById(R.id.settingsProfilesEmpty)
        profilesLoading = findViewById(R.id.settingsProfilesLoading)
        profilesErrorRow = findViewById(R.id.settingsProfilesErrorRow)
        deleteProgressRow = findViewById(R.id.settingsDeleteProgressRow)
        deleteErrorText = findViewById(R.id.settingsDeleteError)
        addProfileButton = findViewById(R.id.settingsAddProfile)
        profilesRetryButton = findViewById(R.id.settingsProfilesRetry)
        versionValue = findViewById(R.id.settingsVersionValue)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) applyInsets()
        findViewById<ImageButton>(R.id.settingsBack).setOnClickListener { finish() }
        findViewById<View>(R.id.settingsThemeRow).setOnClickListener { showThemeDialog() }
        findViewById<View>(R.id.settingsSearchRow).setOnClickListener {
            startActivity(Intent(this, SearchSettingsActivity::class.java))
        }
        findViewById<View>(R.id.settingsStatsRow).setOnClickListener {
            startActivity(Intent(this, UsageStatsActivity::class.java))
        }
        findViewById<View>(R.id.settingsMemoryRow).setOnClickListener {
            startActivity(Intent(this, MemoryActivity::class.java))
        }
        findViewById<View>(R.id.settingsBackupRow).setOnClickListener {
            startActivity(Intent(this, BackupActivity::class.java))
        }
        addProfileButton.setOnClickListener { openProfileEditor(null) }
        profilesRetryButton.setOnClickListener { refreshProfiles() }

        setupDeleteStateObserver()
        updateDeleteControls()
        versionValue.text = versionName()
        updateThemeSummary()
        updateSearchSummary()
    }

    override fun onResume() {
        super.onResume()
        updateThemeSummary()
        updateSearchSummary()
        refreshProfiles()
    }

    private fun updateSearchSummary() {
        lifecycleScope.launch {
            val settings = try {
                container.searchSettings.load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (isFinishing || isDestroyed) return@launch
            searchValue.text = if (settings == null || !settings.isConfigured) {
                getString(R.string.settings_search_summary_not_configured)
            } else {
                getString(R.string.settings_search_summary_configured, when (settings.adapter) {
                    com.lightchat.app.model.SearchAdapter.AGGREGATE -> getString(R.string.settings_search_aggregate)
                    com.lightchat.app.model.SearchAdapter.FREE -> getString(R.string.settings_search_free)
                    com.lightchat.app.model.SearchAdapter.MWMBL -> getString(R.string.settings_search_mwmbl)
                    else -> settings.adapter.label
                })
            }
        }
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

    // ---- Appearance ----

    private fun themeLabelRes(mode: ThemeMode): Int = when (mode) {
        ThemeMode.SYSTEM -> R.string.settings_theme_system
        ThemeMode.LIGHT -> R.string.settings_theme_light
        ThemeMode.DARK -> R.string.settings_theme_dark
    }

    private fun updateThemeSummary() {
        themeValue.setText(themeLabelRes(container.preferences.themeMode))
    }

    private fun showThemeDialog() {
        val modes = ThemeMode.entries.toList()
        val labels = modes.map { getString(themeLabelRes(it)) }.toTypedArray()
        val currentIndex = modes.indexOf(container.preferences.themeMode).coerceAtLeast(0)
        PressAlertDialogBuilder(this)
            .setTitle(R.string.settings_theme_dialog_title)
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                dialog.dismiss()
                applyThemeMode(modes[which])
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    private fun applyThemeMode(mode: ThemeMode) {
        if (container.preferences.themeMode == mode) return
        container.preferences.themeMode = mode
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            },
        )
        updateThemeSummary()
    }

    // ---- API profiles ----

    private fun setupDeleteStateObserver() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.deleteState.collect { state ->
                    val previous = deleteInFlight
                    deleteInFlight = state.deletingProfileId
                    if (state.error) {
                        deleteErrorText.visibility = View.VISIBLE
                    } else {
                        deleteErrorText.visibility = View.GONE
                    }
                    updateDeleteControls()
                    if (previous != null && state.deletingProfileId == null) {
                        if (state.error) {
                            Toast.makeText(
                                this@SettingsActivity,
                                R.string.settings_delete_failed,
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            refreshProfiles()
                        }
                    }
                }
            }
        }
    }

    private fun refreshProfiles() {
        loadJob?.cancel()
        profilesLoading.visibility = View.VISIBLE
        profilesErrorRow.visibility = View.GONE
        loadJob = lifecycleScope.launch {
            val profiles = try {
                container.apiProfiles.listProfiles()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                profilesContainer.removeAllViews()
                profilesEmpty.visibility = View.GONE
                profilesErrorRow.visibility = View.VISIBLE
                profilesLoading.visibility = View.GONE
                updateDeleteControls()
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            renderProfiles(profiles)
            profilesLoading.visibility = View.GONE
            updateDeleteControls()
        }
    }

    private fun renderProfiles(profiles: List<ApiProfile>) {
        profilesContainer.removeAllViews()
        profilesEmpty.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
        profilesErrorRow.visibility = View.GONE
        val inflater = LayoutInflater.from(this)
        val defaultProfileId = container.preferences.defaultProfileId
        for (profile in profiles) {
            val item = inflater.inflate(R.layout.item_profile, profilesContainer, false)
            val name = item.findViewById<TextView>(R.id.settingsProfileName)
            val badge = item.findViewById<TextView>(R.id.settingsProfileDefaultBadge)
            val protocol = item.findViewById<TextView>(R.id.settingsProfileProtocol)
            val url = item.findViewById<TextView>(R.id.settingsProfileUrl)
            val key = item.findViewById<TextView>(R.id.settingsProfileKey)
            val model = item.findViewById<TextView>(R.id.settingsProfileModel)
            val content = item.findViewById<View>(R.id.settingsProfileContent)
            val delete = item.findViewById<ImageButton>(R.id.settingsProfileDelete)

            val displayName = profile.name.trim().ifEmpty { getString(R.string.settings_profile_unnamed) }
            name.text = displayName
            badge.visibility = if (profile.id == defaultProfileId) View.VISIBLE else View.GONE
            protocol.text = profile.protocol.displayName
            url.text = profile.baseUrl
            key.setText(
                if (profile.hasApiKey) R.string.settings_profile_key_saved
                else R.string.settings_profile_key_missing,
            )
            val modelId = profile.defaultModelId?.takeIf { it.isNotBlank() }
            model.text = if (modelId == null) {
                getString(R.string.settings_profile_no_default_model)
            } else {
                getString(R.string.settings_profile_default_model, modelId)
            }
            content.setOnClickListener {
                if (deleteInFlight != null) {
                    showDeleteBusy()
                } else {
                    openProfileEditor(profile.id)
                }
            }
            delete.contentDescription = getString(R.string.settings_delete_profile_cd, displayName)
            delete.setOnClickListener { confirmDelete(profile, displayName) }
            profilesContainer.addView(item)
        }
        applyProfileInteractionState()
    }

    private fun openProfileEditor(profileId: String?) {
        if (deleteInFlight != null) {
            showDeleteBusy()
            return
        }
        startActivity(ProfileEditActivity.newIntent(this, profileId))
    }

    private fun confirmDelete(profile: ApiProfile, displayName: String) {
        if (deleteInFlight != null) {
            showDeleteBusy()
            return
        }
        PressAlertDialogBuilder(this)
            .setTitle(R.string.settings_delete_dialog_title)
            .setMessage(getString(R.string.settings_delete_dialog_message, displayName))
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.common_delete) { _, _ ->
                if (!viewModel.deleteProfile(profile)) {
                    showDeleteBusy()
                } else {
                    deleteInFlight = profile.id
                    deleteErrorText.visibility = View.GONE
                    updateDeleteControls()
                }
            }
            .show()
    }

    private fun showDeleteBusy() {
        deleteProgressRow.visibility = View.VISIBLE
        Toast.makeText(this, R.string.settings_delete_in_progress, Toast.LENGTH_SHORT).show()
    }

    private fun updateDeleteControls() {
        val deleting = deleteInFlight != null
        deleteProgressRow.visibility = if (deleting) View.VISIBLE else View.GONE
        addProfileButton.isEnabled = !deleting
        addProfileButton.alpha = if (deleting) DISABLED_ALPHA else 1f
        profilesRetryButton.isEnabled = !deleting
        profilesRetryButton.alpha = if (deleting) DISABLED_ALPHA else 1f
        applyProfileInteractionState()
    }

    private fun applyProfileInteractionState() {
        val enabled = deleteInFlight == null
        for (index in 0 until profilesContainer.childCount) {
            val item = profilesContainer.getChildAt(index)
            val content = item.findViewById<View>(R.id.settingsProfileContent)
            val delete = item.findViewById<View>(R.id.settingsProfileDelete)
            content.isEnabled = enabled
            delete.isEnabled = enabled
            content.alpha = if (enabled) 1f else DISABLED_ALPHA
            delete.alpha = if (enabled) 1f else DISABLED_ALPHA
        }
    }

    // ---- About ----

    private fun versionName(): String = try {
        @Suppress("DEPRECATION")
        val info = packageManager.getPackageInfo(packageName, 0)
        info.versionName?.takeIf { it.isNotBlank() } ?: getString(R.string.settings_version_unknown)
    } catch (e: Exception) {
        getString(R.string.settings_version_unknown)
    }

    companion object {
        private const val DISABLED_ALPHA = 0.45f
    }
}

/** Delete state kept across configuration changes while the repository write completes. */
internal data class SettingsDeleteState(
    val deletingProfileId: String? = null,
    val error: Boolean = false,
)

internal class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val container: AppContainer
        get() = (getApplication<LightChatApp>()).container

    private val _deleteState = MutableStateFlow(SettingsDeleteState())
    val deleteState: StateFlow<SettingsDeleteState> = _deleteState

    /** Starts deleting [profile]; returns false when another deletion is already in flight. */
    fun deleteProfile(profile: ApiProfile): Boolean {
        if (_deleteState.value.deletingProfileId != null) return false
        _deleteState.value = SettingsDeleteState(deletingProfileId = profile.id)
        viewModelScope.launch {
            try {
                // The delete and the default-profile pointer cleanup must stay together
                // even if the activity goes away mid-write.
                withContext(NonCancellable) {
                    container.apiProfiles.deleteProfile(profile.id)
                    if (container.preferences.defaultProfileId == profile.id) {
                        container.preferences.defaultProfileId = null
                    }
                }
                _deleteState.value = SettingsDeleteState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _deleteState.value = SettingsDeleteState(error = true)
            }
        }
        return true
    }
}
