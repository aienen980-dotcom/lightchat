package com.lightchat.app.audit

import android.animation.ValueAnimator
import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import com.lightchat.app.LightChatApp
import com.lightchat.app.data.backup.BackupCodec
import com.lightchat.app.data.backup.BackupProfile
import com.lightchat.app.data.backup.RestoreMode
import com.lightchat.app.domain.MemoryRetrieval
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.ui.chat.TypingDotsView
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.junit.Assert.*

/** Isolated synthetic fixtures only. The final assertions express the desirable behavior. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Rc4AuditTest {
    private val container get() = (RuntimeEnvironment.getApplication() as LightChatApp).container

    @Test fun mergingOldBackupShouldRespectLocalDeletion() = runBlocking {
        val repo = container.memories
        val backup = container.backup
        val item = requireNotNull(repo.save(MemoryItem(id = "audit-memory", content = "Synthetic apricot preference")))
        val old = BackupCodec.decode(backup.exportJson())
        assertTrue(repo.delete(item.id))
        assertNull(repo.get(item.id))
        assertTrue(repo.isTombstoned(item.content))
        val plan = backup.plan(old, RestoreMode.MERGE)
        assertTrue(plan.canApply)
        assertEquals(0, plan.memoriesAdded)
        assertEquals(1, plan.memoriesSkipped)
        backup.restore(old, RestoreMode.MERGE)
        val now = System.currentTimeMillis()
        val scopes = MemoryRetrieval.scopesFor("test-chat", "test-profile")
        val rows = repo.retrievalCandidates(scopes, now, MemoryRetrieval.queryTerms("apricot"))
        val selected = MemoryRetrieval.select(scopes, rows, "apricot", now)
        println("audit added=${plan.memoriesAdded} allowed=${plan.canApply} tombstone=${repo.isTombstoned(item.content)} selected=${selected.size}")
        assertFalse("An old backup reactivated a locally deleted memory without a conflict", selected.any { it.id == item.id })
    }

    @Test fun backupShouldOmitCustomCredentialValues() = runBlocking {
        val backup = container.backup
        val original = backup.exportDocument()
        val p = BackupProfile("p","Synthetic","OPENAI_CHAT_COMPLETIONS","https://example.invalid",false,
            mapOf("Authorization" to "synthetic-standard-marker","X-Api_Key" to "synthetic-custom-marker"),null,20,10,10)
        val example = original.copy(data = original.data.copy(profiles = listOf(p)))
        val legacy = kotlinx.serialization.json.Json.encodeToString(
            com.lightchat.app.data.backup.BackupDocument.serializer(), example,
        )
        assertTrue(legacy.contains("synthetic-custom-marker"))
        assertFalse(BackupCodec.encode(example).contains("synthetic-custom-marker"))
        backup.restore(BackupCodec.decode(legacy), RestoreMode.MERGE)
        assertTrue(container.apiProfiles.getProfileForNetwork("p")!!.customHeaders.isEmpty())
        val exported = backup.exportJson()
        assertFalse(exported.contains("synthetic-standard-marker"))
        assertFalse("A custom credential header value survived plaintext export", exported.contains("synthetic-custom-marker"))
    }

    @Test fun hidingParentShouldStopWaitingAnimation() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        controller.visible().windowFocusChanged(true)
        val activity = controller.get()
        // Ensure the fixture exercises the normal animation branch regardless of the host defaults.
        ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, 1f)
        val parent = LinearLayout(activity)
        val dots = TypingDotsView(activity)
        parent.addView(dots)
        activity.setContentView(parent)
        val field = TypingDotsView::class.java.getDeclaredField("animator").apply { isAccessible = true }
        fun running() = (field.get(dots) as? ValueAnimator)?.isRunning == true
        // Robolectric's headless window may remain GONE even after visible().
        // Simulate the framework-visible window, without changing the view's animator.
        val info = View::class.java.getDeclaredField("mAttachInfo").apply { isAccessible = true }.get(dots)
        val window = info.javaClass.getDeclaredField("mWindowVisibility").apply { isAccessible = true }
        val previous = window.getInt(info)
        try {
            window.setInt(info, View.VISIBLE)
            dots.visibility = View.INVISIBLE
            dots.visibility = View.VISIBLE
            println("audit attached=${dots.isAttachedToWindow} shown=${dots.isShown} window=${dots.windowVisibility} enabled=${ValueAnimator.areAnimatorsEnabled()} running=${running()}")
            assertTrue("Precondition: dots attached and visible", dots.isShown)
            assertTrue("Precondition: dots animating", running())
            parent.visibility = View.GONE
            println("audit hidden=${!dots.isShown} runningAfterHide=${running()}")
            assertFalse(dots.isShown)
            assertFalse("Waiting animation still running with its parent GONE", running())
            parent.visibility = View.VISIBLE
            assertTrue("Restart after the container becomes visible", running())
        } finally {
            window.setInt(info, previous)
            controller.pause().stop().destroy()
        }
    }
}
