package com.lightchat.app.ui.settings

import android.os.Looper
import android.os.Parcelable
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.lightchat.app.AppContainer
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettingsDraft
import com.lightchat.app.network.search.SearchClient
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class Rc10SettingsTest {
    private val container get() = (RuntimeEnvironment.getApplication() as LightChatApp).container

    private fun waitFor(check: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        }
        fail("Search settings did not finish loading, saving or previewing")
    }

    private fun openSettings(block: SearchSettingsActivity.() -> Unit) {
        val controller = Robolectric.buildActivity(SearchSettingsActivity::class.java).setup()
        try {
            val screen = controller.get()
            waitFor { screen.findViewById<View>(R.id.searchAdapterRow).isEnabled }
            screen.block()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun SearchSettingsActivity.choose(adapter: SearchAdapter) {
        findViewById<View>(R.id.searchAdapterRow).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        val position = SearchAdapter.entries.indexOf(adapter)
        list.performItemClick(list.adapter.getView(position, null, list), position, position.toLong())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun aggregateConsentIsLocalAndScopedToExplicitSelection() {
        val provider = SearchAdapter.FREE
        val app = container
        runBlocking {
            app.searchSettings.save(SearchSettingsDraft(provider,provider.defaultEndpoint)).getOrThrow()
        }
        openSettings {
            assertEquals(View.GONE,findViewById<View>(R.id.aggregateOptions).visibility)
            choose(SearchAdapter.AGGREGATE)
            assertEquals("30",findViewById<EditText>(R.id.searchResultsInput).text.toString())
            val pages = findViewById<CheckBox>(R.id.aggregatePages)
            val bing = findViewById<CheckBox>(R.id.aggregateBing)
            val searx = findViewById<EditText>(R.id.aggregateSearx)
            assertTrue(pages.isEnabled && bing.isEnabled && searx.isEnabled)
            assertFalse(pages.isChecked || bing.isChecked || searx.isSaveEnabled)
            assertEquals("",searx.text.toString())
            pages.performClick()
            bing.performClick()
            searx.setText("https://search.example.org/search?token=fixture")
            findViewById<View>(R.id.searchSaveButton).performClick()
            assertNotNull(searx.error)
            assertFalse(isFinishing)
            searx.setText("https://search.example.org/search")
            findViewById<View>(R.id.searchSaveButton).performClick()
            waitFor { isFinishing }
        }
        openSettings {
            assertTrue(findViewById<CheckBox>(R.id.aggregatePages).isChecked)
            assertTrue(findViewById<CheckBox>(R.id.aggregateBing).isChecked)
            assertEquals("https://search.example.org/search",findViewById<EditText>(R.id.aggregateSearx).text.toString())
            choose(SearchAdapter.MWMBL)
            assertEquals(View.GONE,findViewById<View>(R.id.aggregateOptions).visibility)
        }
        runBlocking {
            val export = app.backup.exportJson()
            assertFalse(export.contains("search.example.org"))
            assertFalse(export.contains("aggregate_bing"))
            assertTrue(app.searchSettings.load().aggregate.pages)
        }
    }

    @Test fun changingToKeyedProviderDoesNotInheritCustomAddressOrHttpConsent() {
        val local = "http://local.test/searx"
        runBlocking {
            container.searchSettings.save(SearchSettingsDraft(SearchAdapter.SEARXNG, local,
                allowInsecureHttp = true)).getOrThrow()
        }
        openSettings {
            val endpoint = findViewById<EditText>(R.id.searchEndpointInput)
            val allowHttp = findViewById<CheckBox>(R.id.searchAllowHttp)
            val key = findViewById<EditText>(R.id.searchKeyInput)
            assertEquals(local, endpoint.text.toString())
            assertTrue(allowHttp.isChecked)
            key.setText("fixture")
            choose(SearchAdapter.DEEPSEEK)
            assertEquals(SearchAdapter.DEEPSEEK.defaultEndpoint, endpoint.text.toString())
            assertFalse(allowHttp.isChecked)
            assertTrue(key.text.isEmpty())
            choose(SearchAdapter.SEARXNG)
            assertEquals(local, endpoint.text.toString())
            assertTrue(allowHttp.isChecked)
        }
    }

    @Test fun previouslySavedCustomBingAddressAndThirtySurviveSwitchBackAndReopen() {
        val saved = "https://search.example.org/rss"
        runBlocking {
            container.searchSettings.save(SearchSettingsDraft(SearchAdapter.BING, saved, maxResults = 30)).getOrThrow()
        }
        openSettings {
            choose(SearchAdapter.SEARXNG)
            assertEquals(View.GONE, findViewById<View>(R.id.searchQuickThirty).visibility)
            choose(SearchAdapter.BING)
            findViewById<View>(R.id.searchSaveButton).performClick()
            waitFor { isFinishing }
        }
        openSettings {
            assertEquals(saved, findViewById<EditText>(R.id.searchEndpointInput).text.toString())
            assertEquals("30", findViewById<EditText>(R.id.searchResultsInput).text.toString())
        }
    }

    @Test fun rejectedEndpointDoesNotPersistCredentialOrReplacePreviousSearchSettings() {
        val safe = "https://search.example.org/search?lang=zh"
        val repo = container.searchSettings
        val preferences = container.preferences
        runBlocking {
            repo.save(SearchSettingsDraft(SearchAdapter.SEARXNG, safe)).getOrThrow()
            val result = repo.save(SearchSettingsDraft(SearchAdapter.SEARXNG, "$safe&api_key=synthetic-marker"))
            assertEquals(safe, preferences.readSearchState().endpoint)
            assertTrue(result.isFailure)
            assertFalse(result.exceptionOrNull()?.message.orEmpty().contains("synthetic-marker"))
        }
    }

    @Test fun legacyCredentialUrlIsNotDisplayedSentOrExported() {
        val app = container
        val old = "https://search.example.org/custom?access_token=synthetic-marker"
        app.preferences.updateSearchState {
            it.copy(adapter = SearchAdapter.SEARXNG.name, endpoint = old, allowInsecureHttp = false) to Unit
        }
        val saved = runBlocking { app.searchSettings.loadForRequest() }
        assertFalse(saved.settings.isConfigured)
        assertNull(saved.apiKey)
        openSettings {
            assertEquals("", findViewById<EditText>(R.id.searchEndpointInput).text.toString())
            assertEquals(getString(R.string.settings_search_endpoint_blocked),
                findViewById<TextView>(R.id.searchKeyState).text.toString())
        }
        val error = assertThrows(com.lightchat.app.data.backup.BackupFormatException::class.java) {
            runBlocking { app.backup.exportJson() }
        }
        assertFalse(error.message.orEmpty().contains("synthetic-marker"))
        runBlocking {
            app.searchSettings.save(SearchSettingsDraft(SearchAdapter.SEARXNG,
                "https://search.example.org/custom?lang=zh")).getOrThrow()
            assertFalse(app.backup.exportJson().contains("synthetic-marker"))
        }
    }

    @Test fun draftSearchKeyIsExcludedFromActivityViewState() {
        runBlocking {
            container.searchSettings.save(SearchSettingsDraft(SearchAdapter.BING,
                SearchAdapter.BING.defaultEndpoint)).getOrThrow()
        }
        openSettings {
            val key = findViewById<EditText>(R.id.searchKeyInput)
            key.setText("synthetic-marker")
            val state = SparseArray<Parcelable>()
            findViewById<View>(R.id.searchSettingsRoot).saveHierarchyState(state)
            assertNull(state.get(R.id.searchKeyInput))
            assertFalse(key.isSaveEnabled)
        }
    }

    private fun firstEditor(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) firstEditor(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    @Test fun bing403PreviewReportsPublicServiceDenialWithoutRequestingAKey() {
        val appContainer = container
        runBlocking {
            appContainer.searchSettings.save(SearchSettingsDraft(SearchAdapter.BING,
                SearchAdapter.BING.defaultEndpoint)).getOrThrow()
        }
        val calls = AtomicInteger()
        // Synthetic response from an application interceptor. No network connection.
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(403).message("Forbidden").body("".toResponseBody()).build()
        }.build()
        val original = appContainer.searchClient
        val field = AppContainer::class.java.getDeclaredField("searchClient").apply { isAccessible = true }
        try {
            field.set(appContainer, SearchClient(http))
            openSettings {
                val preview = findViewById<View>(R.id.searchPreviewButton)
                assertEquals(View.VISIBLE, preview.visibility)
                preview.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                checkNotNull(firstEditor(dialog.window!!.decorView)).setText("Python")
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                val searching = getString(R.string.chat_search_mode_searching)
                waitFor {
                    val current = ShadowDialog.getLatestDialog() as? AlertDialog
                    val message = current?.findViewById<TextView>(android.R.id.message)?.text
                    calls.get() > 0 && current?.isShowing == true && !message.isNullOrEmpty() &&
                        message.toString() != searching
                }
                val result = ShadowDialog.getLatestDialog() as AlertDialog
                assertEquals(1, calls.get())
                assertEquals(getString(R.string.chat_free_denied),
                    result.findViewById<TextView>(android.R.id.message)?.text.toString())
                result.dismiss()
            }
        } finally {
            field.set(appContainer, original)
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
