package com.lightchat.app.ui.settings

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModel
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.security.SecretCipherException
import com.lightchat.app.data.db.ProfileCredentialBinding
import com.lightchat.app.data.db.ProfileCredentialBindingException
import com.lightchat.app.data.db.ProfileCredentialPolicy
import com.lightchat.app.data.db.ProfileChangedException
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ModelClientException
import com.lightchat.app.network.RemoteModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import kotlin.coroutines.resume
import com.lightchat.app.ui.PressAlertDialogBuilder

/**
 * Create or edit an API profile. The stored API key is never read back into the field:
 * leaving the key blank keeps it only for the same origin and protocol. The explicit
 * "clear" checkbox removes it. Test is draft-only; Fetch requires the entire committed
 * form and commits remote models only against that exact saved revision.
 */
class ProfileEditActivity : AppCompatActivity() {

    private lateinit var root: View
    private lateinit var scrollView: ScrollView
    private lateinit var titleView: TextView
    private lateinit var backButton: ImageButton
    private lateinit var nameInput: EditText
    private lateinit var protocolValue: TextView
    private lateinit var baseUrlInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var apiKeyHelper: TextView
    private lateinit var clearKeyCheck: CheckBox
    private lateinit var defaultModelInput: EditText
    private lateinit var allowHttpCheck: CheckBox
    private lateinit var formError: TextView
    private lateinit var statusContainer: LinearLayout
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var testButton: Button
    private lateinit var fetchButton: Button
    private lateinit var fetchHint: TextView
    private lateinit var saveButton: Button

    private val container by lazy { (application as LightChatApp).container }
    private val repo get() = container.apiProfiles

    private var profileId: String? = null
    private var existingProfile: ApiProfile? = null
    private var selectedProtocol: ApiProtocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS
    private var loaded = false
    private var saving = false
    private var networkBusy = false
    private var networkJob: Job? = null
    private var networkGeneration = 0
    private var suppressFieldChanges = false
    private var backCallback: OnBackPressedCallback? = null
    private var protocolDialog: AlertDialog? = null
    private var protocolRowInteractive = false
    private val keyDraft: ProfileKeyDraftViewModel by viewModels()
    private var keyReentryRequired = false
    private var defaultModelExplicitlySelected = false
    private var lastFormBinding: ProfileCredentialBinding? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only API 30+ gets explicit edge-to-edge handling. On API 29 the system
        // decor fits the window and the manifest's adjustResize handles the IME.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        setContentView(R.layout.activity_profile_edit)

        bindViews()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) applyInsets()

        profileId = intent.getStringExtra(EXTRA_PROFILE_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val id = profileId
        titleView.setText(
            if (id == null) R.string.settings_add_profile_title else R.string.settings_edit_profile_title,
        )
        selectedProtocol = ProtocolSelection.resolve(null)
        updateProtocolRowState()
        setupListeners()
        setupBackInterception()

        val hasRestoredForm = savedInstanceState != null && restoreFormState(savedInstanceState)
        if (id == null) {
            loaded = true
            existingProfile = null
            suppressFieldChanges = true
            configureKeyState(clearText = !hasRestoredForm)
            suppressFieldChanges = false
            setFormEnabled(true)
            updateActionAvailability()
        } else {
            loadExisting(id, keepRestoredForm = hasRestoredForm)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!loaded) return
        val input = readInput()
        // The typed replacement survives configuration recreation in RAM only.
        // No SavedStateHandle, Bundle, or hierarchy state contains this value.
        keyDraft.typedKey = input.apiKey
        for ((key, value) in ProfileSavedFormState.encode(input, keyReentryRequired)) {
            when (value) {
                is Boolean -> outState.putBoolean(key, value)
                is String -> outState.putString(key, value)
            }
        }
        outState.putBoolean(STATE_DEFAULT_EXPLICIT, defaultModelExplicitlySelected)
    }

    override fun onDestroy() {
        protocolDialog?.dismiss()
        protocolDialog = null
        super.onDestroy()
    }

    private fun restoreFormState(state: Bundle): Boolean {
        if (!state.getBoolean(ProfileSavedFormState.HAS_FORM, false)) return false
        // Never read or restore the legacy plaintext field from an older instance.
        val legacyKeyState = state.containsKey("profile_edit.api_key")
        state.remove("profile_edit.api_key")
        suppressFieldChanges = true
        try {
            nameInput.setText(state.getString(ProfileSavedFormState.NAME).orEmpty())
            baseUrlInput.setText(state.getString(ProfileSavedFormState.BASE_URL).orEmpty())
            apiKeyInput.setText(keyDraft.typedKey)
            keyReentryRequired = keyDraft.typedKey.isBlank() &&
                (legacyKeyState || state.getBoolean(ProfileSavedFormState.NEEDS_KEY_REENTRY, false))
            defaultModelInput.setText(state.getString(ProfileSavedFormState.DEFAULT_MODEL).orEmpty())
            allowHttpCheck.isChecked = state.getBoolean(ProfileSavedFormState.ALLOW_HTTP, false)
            clearKeyCheck.isChecked = state.getBoolean(ProfileSavedFormState.CLEAR_KEY, false)
            val protocolName = state.getString(ProfileSavedFormState.PROTOCOL)
            selectedProtocol = ProtocolSelection.resolve(protocolName)
            protocolValue.text = selectedProtocol.displayName
            lastFormBinding = currentFormBinding()
            defaultModelExplicitlySelected = lastFormBinding != null && state.getBoolean(STATE_DEFAULT_EXPLICIT, false)
        } finally {
            suppressFieldChanges = false
        }
        updateKeyHelper()
        return true
    }

    private fun bindViews() {
        root = findViewById(R.id.profileEditRoot)
        scrollView = findViewById(R.id.profileEditScroll)
        titleView = findViewById(R.id.profileEditTitle)
        backButton = findViewById(R.id.profileEditBack)
        nameInput = findViewById(R.id.profileEditName)
        protocolValue = findViewById(R.id.profileEditProtocol)
        baseUrlInput = findViewById(R.id.profileEditBaseUrl)
        apiKeyInput = findViewById(R.id.profileEditApiKey)
        apiKeyHelper = findViewById(R.id.profileEditApiKeyHelper)
        clearKeyCheck = findViewById(R.id.profileEditClearKey)
        defaultModelInput = findViewById(R.id.profileEditDefaultModel)
        allowHttpCheck = findViewById(R.id.profileEditAllowHttp)
        formError = findViewById(R.id.profileEditFormError)
        statusContainer = findViewById(R.id.profileEditStatusContainer)
        statusProgress = findViewById(R.id.profileEditStatusProgress)
        statusText = findViewById(R.id.profileEditStatusText)
        testButton = findViewById(R.id.profileEditTest)
        fetchButton = findViewById(R.id.profileEditFetch)
        fetchHint = findViewById(R.id.profileEditFetchHint)
        saveButton = findViewById(R.id.profileEditSave)

        // Only our non-secret form snapshot is serialized. Disable all auto form state
        // (in particular the password field), preventing a hierarchy restore race.
        listOf<View>(
            nameInput,
            protocolValue,
            baseUrlInput,
            apiKeyInput,
            defaultModelInput,
            allowHttpCheck,
            clearKeyCheck,
        ).forEach { it.isSaveEnabled = false }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun setupBackInterception() {
        val callback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (saving) {
                    // The write is already in progress; keep the user here and show it.
                    showStatus(
                        getString(R.string.settings_status_saving),
                        loading = true,
                        tone = StatusTone.NEUTRAL,
                    )
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, callback)
        backCallback = callback
    }

    private fun setupListeners() {
        backButton.setOnClickListener {
            if (saving) {
                showStatus(getString(R.string.settings_status_saving), loading = true, tone = StatusTone.NEUTRAL)
            } else {
                finish()
            }
        }
        saveButton.setOnClickListener { onSaveClicked() }
        testButton.setOnClickListener { onTestClicked() }
        fetchButton.setOnClickListener { onFetchClicked() }
        protocolValue.setOnClickListener {
            if (canSelectProtocol()) showProtocolPicker()
        }

        nameInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                baseUrlInput.requestFocus()
                true
            } else {
                false
            }
        }
        baseUrlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                if (apiKeyInput.isEnabled) apiKeyInput.requestFocus() else defaultModelInput.requestFocus()
                true
            } else {
                false
            }
        }
        apiKeyInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                defaultModelInput.requestFocus()
                true
            } else {
                false
            }
        }
        defaultModelInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                defaultModelInput.clearFocus()
                hideKeyboard()
                true
            } else {
                false
            }
        }

        nameInput.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) = onFieldEdited()
        })
        baseUrlInput.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) = onFieldEdited()
        })
        defaultModelInput.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                onFieldEdited()
                if (!suppressFieldChanges) {
                    defaultModelExplicitlySelected = currentFormBinding() != null
                    updateKeyHelper()
                }
            }
        })
        apiKeyInput.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                updateKeyHelper()
                onFieldEdited()
            }
        })

        clearKeyCheck.setOnCheckedChangeListener { _, checked ->
            if (suppressFieldChanges) return@setOnCheckedChangeListener
            if (checked) {
                suppressFieldChanges = true
                try {
                    if (!apiKeyInput.text.isNullOrEmpty()) apiKeyInput.setText("")
                } finally {
                    suppressFieldChanges = false
                }
            }
            apiKeyInput.isEnabled = loaded && !saving && !checked
            updateKeyHelper()
            onFieldEdited()
        }
        allowHttpCheck.setOnCheckedChangeListener { _, _ -> onFieldEdited() }
    }

    /**
     * Any field change invalidates the previous test/fetch result (and cancels an in-flight
     * request whose result would describe values that are no longer in the form).
     */
    private fun onFieldEdited() {
        if (suppressFieldChanges) return
        val binding = currentFormBinding()
        if (binding != lastFormBinding) {
            defaultModelExplicitlySelected = false
            lastFormBinding = binding
        }
        updateKeyHelper()
        clearFieldError()
        if (networkBusy) {
            cancelNetworkWork()
        } else if (!saving) {
            hideStatus()
        }
        updateActionAvailability()
    }

    // ---- Loading ----

    private fun loadExisting(id: String, keepRestoredForm: Boolean) {
        setFormEnabled(false)
        updateActionAvailability()
        lifecycleScope.launch {
            val profile = try {
                repo.getProfile(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (isFinishing || isDestroyed) return@launch
            if (profile == null) {
                loaded = false
                existingProfile = null
                updateActionAvailability()
                showFormError(getString(R.string.settings_error_profile_load_failed))
                return@launch
            }
            existingProfile = profile
            loaded = true
            if (keepRestoredForm) {
                // Keep the user's unsaved edits and typed key; only refresh key-related UI.
                configureKeyState(clearText = false)
            } else {
                bindExisting(profile)
            }
            setFormEnabled(true)
            updateActionAvailability()
        }
    }

    private fun bindExisting(profile: ApiProfile) {
        suppressFieldChanges = true
        try {
            nameInput.setText(profile.name)
            baseUrlInput.setText(profile.baseUrl)
            selectedProtocol = ProtocolSelection.resolveStored(profile.protocol)
            protocolValue.text = selectedProtocol.displayName
            defaultModelInput.setText(profile.defaultModelId.orEmpty())
            allowHttpCheck.isChecked = profile.allowInsecureHttp
        } finally {
            suppressFieldChanges = false
        }
        lastFormBinding = currentFormBinding()
        defaultModelExplicitlySelected = false
        configureKeyState(clearText = true)
    }

    private fun currentFormBinding(): ProfileCredentialBinding? =
        ProfileCredentialPolicy.binding(ProfileFormMapper.toProfile(existingProfile, readInput()))

    private fun setFormEnabled(enabled: Boolean) {
        nameInput.isEnabled = enabled
        baseUrlInput.isEnabled = enabled
        defaultModelInput.isEnabled = enabled
        allowHttpCheck.isEnabled = enabled
        clearKeyCheck.isEnabled = enabled
        apiKeyInput.isEnabled = enabled && !clearKeyCheck.isChecked
    }

    private fun configureKeyState(clearText: Boolean) {
        val hasSavedKey = existingProfile?.hasApiKey == true
        clearKeyCheck.visibility = if (hasSavedKey) View.VISIBLE else View.GONE
        if (!hasSavedKey && clearKeyCheck.isChecked) {
            suppressFieldChanges = true
            try {
                clearKeyCheck.isChecked = false
            } finally {
                suppressFieldChanges = false
            }
        }
        apiKeyInput.hint = getString(
            if (hasSavedKey) R.string.settings_api_key_hint_saved else R.string.settings_api_key_hint_new,
        )
        if (clearText) {
            suppressFieldChanges = true
            try {
                apiKeyInput.setText("")
            } finally {
                suppressFieldChanges = false
            }
        }
        apiKeyInput.isEnabled = loaded && !saving && !clearKeyCheck.isChecked
        updateKeyHelper()
    }

    private fun updateKeyHelper() {
        val typed = !apiKeyInput.text.isNullOrBlank()
        val hasSavedKey = existingProfile?.hasApiKey == true
        val clearing = hasSavedKey && clearKeyCheck.isChecked
        val changedBinding = existingProfile?.let {
            !ProfileCredentialPolicy.sameBinding(it, ProfileFormMapper.toProfile(it, readInput()))
        } == true
        apiKeyInput.hint = getString(
            if (hasSavedKey && changedBinding) R.string.settings_api_key_hint_rebind
            else if (hasSavedKey) R.string.settings_api_key_hint_saved
            else R.string.settings_api_key_hint_new,
        )
        val textRes: Int
        var warning = false
        when {
            keyReentryRequired && !typed && !clearing -> {
                textRes = R.string.settings_profile_key_reenter_after_restart
                warning = true
            }
            changedBinding && hasSavedKey && !typed && !clearing -> {
                textRes = R.string.settings_profile_key_rebind_required
                warning = true
            }
            changedBinding -> {
                textRes = R.string.settings_profile_rebind_notice
                warning = true
            }
            typed -> textRes = if (hasSavedKey) {
                R.string.settings_api_key_helper_replacing_saved
            } else {
                R.string.settings_api_key_helper_new
            }
            clearing -> textRes = R.string.settings_api_key_helper_clearing
            hasSavedKey -> textRes = R.string.settings_api_key_helper_saved
            else -> {
                textRes = R.string.settings_api_key_helper_blank
                warning = true
            }
        }
        apiKeyHelper.setText(textRes)
        apiKeyHelper.setTextColor(
            ContextCompat.getColor(this, if (warning) R.color.lc_danger else R.color.lc_text_secondary),
        )
    }

    // ---- Save ----

    private fun onSaveClicked() {
        if (saving || networkBusy || !loaded) return
        val input = readInput()
        if (!validateForSave(input)) return
        val explicitDefault = defaultModelExplicitlySelected

        // Cancel/invalidate any previous test or fetch before writing, and wait for it to
        // finish so a stale fetch cannot write old metadata over this save.
        val pendingNetworkJob = networkJob
        pendingNetworkJob?.cancel()
        networkGeneration++
        networkBusy = false
        networkJob = null
        saving = true
        clearFieldError()
        setFormEnabled(false)
        updateActionAvailability()
        showStatus(getString(R.string.settings_status_saving), loading = true, tone = StatusTone.NEUTRAL)
        lifecycleScope.launch {
            try {
                pendingNetworkJob?.join()
                val profile = ProfileFormMapper.toProfile(existingProfile, input)
                repo.saveProfile(
                    profile = profile,
                    newApiKey = ProfileFormMapper.newApiKey(input),
                    clearApiKey = ProfileFormMapper.clearApiKey(input),
                    defaultModelExplicitlySelected = explicitDefault,
                )
                keyDraft.typedKey = ""
                if (!isFinishing && !isDestroyed) finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                saving = false
                if (!isFinishing && !isDestroyed) {
                    setFormEnabled(true)
                    updateActionAvailability()
                    hideStatus()
                    showFormError(getString(
                        if (e is ProfileCredentialBindingException) R.string.settings_profile_key_rebind_required
                        else R.string.settings_error_save_failed,
                    ))
                }
            }
        }
    }

    // ---- Test connection ----

    private fun onTestClicked() {
        if (!loaded || saving || networkBusy) return
        val input = readInput()
        if (!validateBaseUrlOnly(input) || !validateCredentialDecision(input)) return
        val expected = existingProfile

        val pendingNetworkJob = networkJob
        pendingNetworkJob?.cancel()
        val generation = beginNetworkOperation(R.string.settings_status_testing)
        networkJob = lifecycleScope.launch {
            try {
                pendingNetworkJob?.join()
                if (!isCurrent(generation)) return@launch
                val effective = resolveNetworkProfile(expected, input)
                if (!isCurrent(generation)) return@launch
                val startedAt = System.nanoTime()
                val models = container.modelClients.listModels(effective)
                val latencyMs = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
                if (!isCurrent(generation)) return@launch
                showStatus(
                    buildTestSuccessMessage(models.size, latencyMs),
                    loading = false,
                    tone = StatusTone.SUCCESS,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProfileCredentialBindingException) {
                if (isCurrent(generation)) showStatus(getString(R.string.settings_profile_key_rebind_required), false, StatusTone.ERROR)
            } catch (e: ProfileChangedException) {
                if (isCurrent(generation)) showStatus(getString(R.string.settings_profile_changed_reload), false, StatusTone.ERROR)
            } catch (e: SecretCipherException) {
                if (isCurrent(generation)) {
                    showStatus(
                        getString(R.string.settings_error_key_unreadable),
                        loading = false,
                        tone = StatusTone.ERROR,
                    )
                }
            } catch (e: ModelClientException) {
                if (isCurrent(generation)) {
                    showStatus(
                        getString(R.string.settings_test_failed, describeNetworkError(e)),
                        loading = false,
                        tone = StatusTone.ERROR,
                    )
                }
            } catch (e: Exception) {
                if (isCurrent(generation)) {
                    showStatus(
                        getString(R.string.settings_error_network_generic),
                        loading = false,
                        tone = StatusTone.ERROR,
                    )
                }
            } finally {
                finishNetworkOperation(generation, coroutineContext[Job])
            }
        }
    }

    // ---- Fetch models ----

    private fun onFetchClicked() {
        if (!loaded || saving || networkBusy) return
        val input = readInput()
        val expected = existingProfile
        if (expected == null || ProfileFetchRules.requiresSave(expected, input)) {
            showStatus(getString(R.string.settings_error_save_first), false, StatusTone.ERROR)
            return
        }
        if (!validateBaseUrlOnly(input) || !validateCredentialDecision(input)) return

        val pendingNetworkJob = networkJob
        pendingNetworkJob?.cancel()
        val generation = beginNetworkOperation(R.string.settings_status_fetching)
        networkJob = lifecycleScope.launch {
            try {
                pendingNetworkJob?.join()
                if (!isCurrent(generation)) return@launch
                val effective = resolveNetworkProfile(expected, input)
                if (!isCurrent(generation)) return@launch
                val models = container.modelClients.listModels(effective)
                if (!isCurrent(generation)) return@launch
                if (models.isEmpty()) {
                    showStatus(getString(R.string.settings_fetch_empty), false, StatusTone.ERROR)
                    return@launch
                }
                if (!isCurrent(generation)) return@launch
                hideStatus()
                val selected = chooseModelsToKeep(models)
                if (!isCurrent(generation)) return@launch
                if (selected == null) {
                    showStatus(getString(R.string.settings_fetch_select_cancel), false, StatusTone.NEUTRAL)
                    return@launch
                }
                showStatus(getString(R.string.settings_status_saving_models), loading = true, tone = StatusTone.NEUTRAL)
                // Models and an optional auto-default are written atomically, conditional
                // on the exact committed revision from which this request was issued.
                val committed = try {
                    repo.saveFetchedModels(expected, selected)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isCurrent(generation)) {
                        showStatus(getString(R.string.settings_error_save_models_failed), false, StatusTone.ERROR)
                    }
                    return@launch
                }
                if (!isCurrent(generation)) return@launch
                if (committed == null) {
                    showStatus(getString(R.string.settings_profile_changed_reload), false, StatusTone.ERROR)
                    return@launch
                }
                existingProfile = committed
                val oldDefault = expected.defaultModelId?.trim().orEmpty()
                val newDefault = committed.defaultModelId?.trim().orEmpty()
                val changedDefault = newDefault.isNotEmpty() && newDefault != oldDefault
                if (changedDefault && defaultModelInput.text?.toString()?.trim() == oldDefault) {
                    suppressFieldChanges = true
                    try {
                        defaultModelInput.setText(newDefault)
                    } finally {
                        suppressFieldChanges = false
                    }
                }
                val fetchedMessage = resources.getQuantityString(
                    R.plurals.settings_models_kept, selected.size, selected.size,
                )
                val message = if (changedDefault) {
                    fetchedMessage + " " + getString(R.string.settings_fetch_auto_default, newDefault)
                } else fetchedMessage
                showStatus(message, false, StatusTone.SUCCESS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProfileCredentialBindingException) {
                if (isCurrent(generation)) showStatus(getString(R.string.settings_profile_key_rebind_required), false, StatusTone.ERROR)
            } catch (e: ProfileChangedException) {
                if (isCurrent(generation)) showStatus(getString(R.string.settings_profile_changed_reload), false, StatusTone.ERROR)
            } catch (e: SecretCipherException) {
                if (isCurrent(generation)) showStatus(getString(R.string.settings_error_key_unreadable), false, StatusTone.ERROR)
            } catch (e: ModelClientException) {
                if (isCurrent(generation)) showStatus(getString(R.string.settings_fetch_failed, describeNetworkError(e)), false, StatusTone.ERROR)
            } catch (e: Exception) {
                if (isCurrent(generation)) showStatus(getString(R.string.settings_error_network_generic), false, StatusTone.ERROR)
            } finally {
                finishNetworkOperation(generation, coroutineContext[Job])
            }
        }
    }

    /**
     * Remote models replace the profile's remote set only after the user picks
     * which ones to keep. All entries start checked; cancelling leaves the
     * existing remote list untouched.
     */
    private suspend fun chooseModelsToKeep(models: List<RemoteModel>): List<RemoteModel>? =
        suspendCancellableCoroutine { continuation ->
            val checks = models.map { model ->
                CheckBox(this).apply {
                    text = model.displayName?.takeIf { it.isNotBlank() } ?: model.id
                    isChecked = true
                    setTextColor(getColor(R.color.lc_text))
                    textSize = 15f
                    minHeight = dp(48)
                    setPadding(0, dp(4), 0, dp(4))
                }
            }
            val list = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(8), dp(24), 0)
            }
            checks.forEach { list.addView(it) }
            val scroll = ScrollView(this).apply { addView(list) }
            var finished = false
            fun finish(result: List<RemoteModel>?) {
                if (finished) return
                finished = true
                if (continuation.isActive) continuation.resume(result)
            }
            val dialog = PressAlertDialogBuilder(this)
                .setTitle(R.string.settings_fetch_select_title)
                .setView(scroll)
                .setPositiveButton(R.string.common_save, null)
                .setNegativeButton(R.string.common_cancel, null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val selected = models.filterIndexed { index, _ -> checks[index].isChecked }
                    if (selected.isEmpty()) {
                        Toast.makeText(this, R.string.settings_fetch_select_empty, Toast.LENGTH_SHORT).show()
                    } else {
                        finish(selected)
                        dialog.dismiss()
                    }
                }
            }
            dialog.setOnDismissListener { finish(null) }
            dialog.show()
        }

    // ---- Shared helpers ----

    private fun beginNetworkOperation(statusRes: Int): Int {
        protocolDialog?.dismiss()
        networkGeneration++
        val generation = networkGeneration
        networkBusy = true
        clearFieldError()
        updateActionAvailability()
        showStatus(getString(statusRes), loading = true, tone = StatusTone.NEUTRAL)
        return generation
    }

    private fun cancelNetworkWork() {
        networkGeneration++
        networkBusy = false
        networkJob?.cancel()
        if (!saving) hideStatus()
    }

    private fun finishNetworkOperation(generation: Int, finishedJob: Job?) {
        if (generation != networkGeneration) {
            // A cancelled/superseded job is finishing; only clear the tracked job if a
            // newer operation has not already replaced it.
            if (networkJob === finishedJob) networkJob = null
            if (!isFinishing && !isDestroyed) updateActionAvailability()
            return
        }
        networkBusy = false
        networkJob = null
        if (!isFinishing && !isDestroyed) updateActionAvailability()
    }

    private fun isCurrent(generation: Int): Boolean =
        generation == networkGeneration && !isFinishing && !isDestroyed

    private fun readInput(): ProfileFormInput {
        val hasSavedKey = existingProfile?.hasApiKey == true
        return ProfileFormInput(
            name = nameInput.text?.toString().orEmpty(),
            baseUrl = baseUrlInput.text?.toString().orEmpty(),
            apiKey = apiKeyInput.text?.toString().orEmpty(),
            clearSavedKey = hasSavedKey && clearKeyCheck.isChecked,
            protocol = selectedProtocol,
            defaultModelId = defaultModelInput.text?.toString().orEmpty(),
            allowInsecureHttp = allowHttpCheck.isChecked,
        )
    }

    private fun validateForSave(input: ProfileFormInput): Boolean {
        if (!ProfileFormValidator.isNameValid(input.name)) {
            nameInput.error = getString(R.string.settings_error_name_blank)
            scrollToField(nameInput)
            nameInput.requestFocus()
            return false
        }
        return validateBaseUrlOnly(input) && validateCredentialDecision(input)
    }

    private fun validateCredentialDecision(input: ProfileFormInput): Boolean {
        val replacement = ProfileFormMapper.newApiKey(input)
        val clear = ProfileFormMapper.clearApiKey(input)
        val error = if (keyReentryRequired && replacement == null && !clear) {
            R.string.settings_profile_key_reenter_after_restart
        } else {
            try {
                ProfileCredentialPolicy.requireKeyDecision(
                    existingProfile, ProfileFormMapper.toProfile(existingProfile, input), replacement, clear,
                )
                return true
            } catch (_: ProfileCredentialBindingException) {
                R.string.settings_profile_key_rebind_required
            }
        }
        showFormError(getString(error))
        scrollToField(apiKeyInput)
        if (apiKeyInput.isEnabled) apiKeyInput.requestFocus()
        return false
    }

    private fun validateBaseUrlOnly(input: ProfileFormInput): Boolean {
        return when (ProfileFormValidator.validateBaseUrl(input.baseUrl, input.allowInsecureHttp)) {
            null -> true
            UrlError.BLANK -> {
                baseUrlInput.error = getString(R.string.settings_error_url_blank)
                scrollToField(baseUrlInput)
                baseUrlInput.requestFocus()
                false
            }
            UrlError.INVALID -> {
                baseUrlInput.error = getString(R.string.settings_error_url_invalid)
                scrollToField(baseUrlInput)
                baseUrlInput.requestFocus()
                false
            }
            UrlError.QUERY_OR_FRAGMENT -> {
                baseUrlInput.error = getString(R.string.settings_error_url_query_fragment)
                scrollToField(baseUrlInput)
                baseUrlInput.requestFocus()
                false
            }
            UrlError.INSECURE_NOT_ALLOWED -> {
                baseUrlInput.error = getString(R.string.settings_error_url_insecure)
                scrollToField(baseUrlInput)
                baseUrlInput.requestFocus()
                false
            }
        }
    }

    private suspend fun resolveNetworkProfile(expected: ApiProfile?, input: ProfileFormInput): ApiProfile =
        ProfileNetworkResolver.resolve(expected, input, repo::getProfile, repo::getProfileForNetwork)

    private fun buildTestSuccessMessage(modelCount: Int, latencyMs: Long): String {
        val parts = ArrayList<String>()
        parts.add(getString(R.string.settings_test_success))
        parts.add(resources.getQuantityString(R.plurals.settings_model_count, modelCount, modelCount))
        parts.add(getString(R.string.settings_latency_ms, latencyMs))
        return parts.joinToString(" · ")
    }

    private fun describeNetworkError(error: ModelClientException): String {
        val label = getString(kindLabelRes(error.kind))
        val detail = error.detail?.trim().orEmpty()
        return if (detail.isEmpty()) {
            label
        } else {
            getString(R.string.settings_error_with_detail, label, detail)
        }
    }

    private fun kindLabelRes(kind: ChatErrorKind): Int = when (kind) {
        ChatErrorKind.AUTH -> R.string.settings_error_kind_auth
        ChatErrorKind.FORBIDDEN -> R.string.settings_error_kind_forbidden
        ChatErrorKind.NOT_FOUND -> R.string.settings_error_kind_not_found
        ChatErrorKind.RATE_LIMIT -> R.string.settings_error_kind_rate_limit
        ChatErrorKind.SERVER -> R.string.settings_error_kind_server
        ChatErrorKind.TIMEOUT -> R.string.settings_error_kind_timeout
        ChatErrorKind.NETWORK -> R.string.settings_error_kind_network
        ChatErrorKind.INVALID_REQUEST -> R.string.settings_error_kind_invalid_request
        ChatErrorKind.CONTEXT_LENGTH -> R.string.settings_error_kind_context_length
        ChatErrorKind.UNSUPPORTED_PROTOCOL -> R.string.settings_error_kind_unsupported_protocol
        else -> R.string.settings_error_kind_unknown
    }

    private fun showProtocolPicker() {
        if (!canSelectProtocol()) return
        val protocols = ProtocolSelection.options
        val labels = ProtocolSelection.labels(protocols)
        protocolDialog?.dismiss()
        val dialog = PressAlertDialogBuilder(this)
            .setTitle(R.string.settings_protocol_dialog_title)
            .setSingleChoiceItems(
                labels,
                ProtocolSelection.checkedIndex(protocols, selectedProtocol),
            ) { d, which ->
                d.dismiss()
                protocols.getOrNull(which)?.let { applySelectedProtocol(it) }
            }
            .setNegativeButton(R.string.common_cancel, null)
            .create()
        dialog.setOnDismissListener {
            if (protocolDialog === dialog) protocolDialog = null
        }
        protocolDialog = dialog
        dialog.show()
    }

    private fun canSelectProtocol(): Boolean =
        loaded && !saving && !networkBusy && networkJob == null &&
            ProtocolSelection.canChoose()

    private fun applySelectedProtocol(protocol: ApiProtocol) {
        if (protocol == selectedProtocol) {
            updateProtocolRowState()
            return
        }
        selectedProtocol = protocol
        updateProtocolRowState()
        // Any test/fetch status described the previous protocol; onFieldEdited clears
        // it (and cancels an in-flight request defensively).
        onFieldEdited()
    }

    /**
     * Keeps the protocol row label, affordance and enabled state in sync with the
     * loading/saving/network state so the picker cannot be opened while busy.
     */
    private fun updateProtocolRowState() {
        // Also wait for a just-cancelled network job to finish so it cannot still be
        // writing protocol-specific results while another protocol becomes selectable.
        val canEdit = loaded && !saving && !networkBusy && networkJob == null
        val canChoose = canEdit && ProtocolSelection.canChoose()
        val label = selectedProtocol.displayName
        if (protocolValue.text.toString() != label) {
            protocolValue.text = label
        }
        protocolValue.isEnabled = canEdit
        protocolValue.isClickable = canChoose
        protocolValue.isFocusable = canChoose
        protocolValue.alpha = if (canEdit) 1f else DISABLED_ALPHA
        if (protocolRowInteractive != canChoose) {
            protocolRowInteractive = canChoose
            protocolValue.setCompoundDrawablesRelativeWithIntrinsicBounds(
                0,
                0,
                if (canChoose) R.drawable.ic_chat_chevron_right else 0,
                0,
            )
            protocolValue.compoundDrawableTintList = if (canChoose) {
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.lc_text_secondary))
            } else {
                null
            }
            if (!canChoose && protocolValue.hasFocus()) protocolValue.clearFocus()
        }
        protocolValue.contentDescription = if (canChoose) {
            getString(R.string.settings_protocol_change_cd, label)
        } else {
            null
        }
    }

    private enum class StatusTone { NEUTRAL, SUCCESS, ERROR }

    private fun showStatus(message: String, loading: Boolean, tone: StatusTone) {
        statusProgress.visibility = if (loading) View.VISIBLE else View.GONE
        statusText.text = message
        statusText.setTextColor(
            ContextCompat.getColor(
                this,
                when (tone) {
                    StatusTone.NEUTRAL -> R.color.lc_text_secondary
                    StatusTone.SUCCESS -> R.color.lc_success
                    StatusTone.ERROR -> R.color.lc_danger
                },
            ),
        )
        statusContainer.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        statusContainer.visibility = View.GONE
        statusProgress.visibility = View.GONE
    }

    private fun showFormError(message: String) {
        formError.text = message
        formError.visibility = View.VISIBLE
    }

    private fun clearFieldError() {
        if (nameInput.error != null) nameInput.error = null
        if (baseUrlInput.error != null) baseUrlInput.error = null
        if (formError.visibility == View.VISIBLE) formError.visibility = View.GONE
    }

    private fun updateActionAvailability() {
        val ready = loaded
        val networkEnabled = ready && !saving && !networkBusy
        saveButton.isEnabled = networkEnabled
        testButton.isEnabled = networkEnabled
        fetchButton.isEnabled = networkEnabled && profileId != null
        backButton.isEnabled = !saving
        saveButton.alpha = if (saveButton.isEnabled) 1f else DISABLED_ALPHA
        testButton.alpha = if (testButton.isEnabled) 1f else DISABLED_ALPHA
        fetchButton.alpha = if (fetchButton.isEnabled) 1f else DISABLED_ALPHA
        fetchHint.visibility = if (ready && ProfileFetchRules.requiresSave(existingProfile, readInput())) View.VISIBLE else View.GONE
        updateProtocolRowState()
        backCallback?.isEnabled = saving
    }

    private fun scrollToField(view: View) {
        scrollView.post {
            scrollView.smoothScrollTo(0, (view.top - dp(24)).coerceAtLeast(0))
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private abstract class SimpleTextWatcher : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
    }

    companion object {
        const val EXTRA_PROFILE_ID = "com.lightchat.app.ui.settings.EXTRA_PROFILE_ID"
        private const val DISABLED_ALPHA = 0.45f
        private const val STATE_DEFAULT_EXPLICIT = "profile_edit.default_explicit"

        fun newIntent(context: Context, profileId: String? = null): Intent {
            val intent = Intent(context, ProfileEditActivity::class.java)
            if (!profileId.isNullOrBlank()) intent.putExtra(EXTRA_PROFILE_ID, profileId)
            return intent
        }
    }
}

/** Retained only by this Activity's ViewModelStore, never saved or shared with another profile. */
class ProfileKeyDraftViewModel : ViewModel() {
    var typedKey: String = ""
    override fun onCleared() {
        typedKey = ""
        super.onCleared()
    }
}
