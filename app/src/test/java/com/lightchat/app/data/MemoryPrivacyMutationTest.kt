package com.lightchat.app.data

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.SearchMode
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MemoryPrivacyMutationTest {
    private object Store : MemoryPrivacyStore {
        override fun readGlobalEnabled() = true
        override fun readConversationEnabled(conversationId: String) = true
        override fun writeGlobalEnabled(enabled: Boolean) = true
        override fun writeConversationEnabled(conversationId: String, enabled: Boolean) = true
    }
    private val profile = ApiProfile(id="p",baseUrl="https://model.example.invalid/v1")
    private val recipient = requireNotNull(MemoryRecipient.from(profile,"m"))
    private val target=ChatTarget.Persisted("c")
    private val url="https://model.example.invalid/v1/chat/completions".toHttpUrl()

    private fun read(c:MemoryPrivacyController,id:String="r") =
        c.beginRead(RunIdentity(target,id),recipient,"draft",SearchMode.OFF)

    @Test fun oldSnapshotDeniedBeforeStorageEditAndNeverReappearsAfterCommit() {
        val c=MemoryPrivacyController(Store)
        val old=requireNotNull(read(c))
        val guard=old.requestGuard(false)
        c.beginMemoryMutation().use {
            assertFalse(old.mayRead())
            assertNull(read(c,"during"))
            assertNull(guard.admit(profile,"m","c",url) { "old normal text" })
        }
        assertFalse(old.mayRead())
        assertNull(guard.admit(profile,"m","c",url) { "old normal text" })
        assertTrue(requireNotNull(read(c,"new")).mayRead())
    }

    @Test fun overlappingWritersMustBothFinishAndCloseIsIdempotent() {
        val c=MemoryPrivacyController(Store)
        val a=c.beginMemoryMutation()
        val b=c.beginMemoryMutation()
        try {
            a.close()
            assertNull(read(c))
            a.close()
            assertNull(read(c))
        } finally {
            b.close()
            a.close()
        }
        assertTrue(requireNotNull(read(c)).mayRead())
    }

    @Test fun mutationRevokesPendingAndOldSensitiveGrantAndDoesNotChangeReadSwitch() {
        val c=MemoryPrivacyController(Store)
        assertTrue(c.armSensitive(target,"draft",recipient,SearchMode.OFF))
        val old=requireNotNull(read(c))
        assertTrue(old.sensitiveGranted)
        assertTrue(c.armSensitive(target,"next",recipient,SearchMode.OFF))
        c.beginMemoryMutation().use {
            assertFalse(old.maySendSensitive())
            assertFalse(c.isArmed(target,"next",recipient,SearchMode.OFF))
            assertFalse(c.armSensitive(target,"x",recipient,SearchMode.OFF))
        }
        assertTrue(c.globalEnabled() && c.conversationEnabled("c"))
        assertFalse(requireNotNull(c.beginRead(RunIdentity(target,"later"),recipient,"next",SearchMode.OFF)).sensitiveGranted)
    }

    @Test fun actualOpenerIsOrderedBeforeAConcurrentMutationAndNoFurtherOldOpener() {
        val c=MemoryPrivacyController(Store)
        val guard=requireNotNull(read(c)).requestGuard(false)
        val enter=CountDownLatch(1); val release=CountDownLatch(1)
        val mutationStarted=CountDownLatch(1); val writerEntered=CountDownLatch(1)
        val exec=Executors.newFixedThreadPool(2)
        try {
            val request=exec.submit<Int?> {
                guard.admit(profile,"m","c",url) {
                    enter.countDown(); check(release.await(3,TimeUnit.SECONDS)); 1
                }
            }
            assertTrue(enter.await(3,TimeUnit.SECONDS))
            val writer=exec.submit {
                mutationStarted.countDown()
                c.beginMemoryMutation().use { writerEntered.countDown() }
            }
            assertTrue(mutationStarted.await(3,TimeUnit.SECONDS))
            try { assertFalse(writerEntered.await(100,TimeUnit.MILLISECONDS)) } finally { release.countDown() }
            assertEquals(1,request.get(3,TimeUnit.SECONDS))
            writer.get(3,TimeUnit.SECONDS)
            assertNull(guard.admit(profile,"m","c",url) { 2 })
        } finally { release.countDown(); exec.shutdownNow() }
    }
}
