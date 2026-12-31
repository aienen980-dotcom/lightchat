package com.lightchat.app.ui.settings

import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettingsDraft
import kotlinx.coroutines.runBlocking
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
class Rc7FreeSettingsTest {
    private fun awaitReady(ready: () -> Boolean) {
        val end = System.nanoTime() + 6_000_000_000
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ready()) return
            Thread.sleep(10)
        }
        fail("Search settings did not finish loading or saving")
    }

    @Test fun optInHidesKeysAndPreviewDoesNotSaveAnUnsubmittedChange() {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        val repo = app.container.searchSettings
        runBlocking {
            repo.save(SearchSettingsDraft(SearchAdapter.BING, "http://local.test/rss",
                allowInsecureHttp = true)).getOrThrow()
        }
        val controller = Robolectric.buildActivity(SearchSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val row = activity.findViewById<View>(R.id.searchAdapterRow)
            val button = activity.findViewById<View>(R.id.searchPreviewButton)
            awaitReady { row.isEnabled }
            assertEquals(View.GONE, button.visibility)
            row.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val picker = ShadowDialog.getLatestDialog() as AlertDialog
            val list = picker.listView
            val index = SearchAdapter.entries.indexOf(SearchAdapter.FREE)
            list.performItemClick(list.adapter.getView(index, null, list), index, index.toLong())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, button.visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.searchKeyInput).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.searchAllowHttp).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.searchEndpointInput).visibility)
            val info = activity.findViewById<TextView>(R.id.searchFreeInfo).text.toString()
            for (name in listOf("Mwmbl", "维基百科", "jsDelivr", "BWIKI", "Python", "Coinbase")) {
                assertTrue(name, info.contains(name))
            }
            val quick = activity.findViewById<View>(R.id.searchQuickThirty)
            assertEquals(View.VISIBLE, quick.visibility)
            quick.performClick()
            assertEquals("30", activity.findViewById<TextView>(R.id.searchResultsInput).text.toString())
            button.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val preview = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(preview.isShowing)
            preview.dismiss()
            assertEquals(SearchAdapter.BING, runBlocking { repo.load().adapter })
            activity.findViewById<View>(R.id.searchSaveButton).performClick()
            awaitReady { activity.isFinishing }
            val saved = runBlocking { repo.load() }
            assertEquals(SearchAdapter.FREE, saved.adapter)
            assertFalse(saved.hasApiKey || saved.allowInsecureHttp)
            assertEquals(30, saved.maxResults)
            assertTrue(saved.isConfigured)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
