package com.lightchat.app.data

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.SearchMode
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MemoryPrivacyControllerTest {
    private class Store : MemoryPrivacyStore {
        var global = true
        val conversations = mutableMapOf<String, Boolean>()
        var failWrites = false
        override fun readGlobalEnabled() = global
        override fun readConversationEnabled(conversationId: String) = conversations[conversationId] ?: true
        override fun writeGlobalEnabled(enabled: Boolean): Boolean {
            if (failWrites) return false
            global = enabled
            return true
        }
        override fun writeConversationEnabled(conversationId: String, enabled: Boolean): Boolean {
            if (failWrites) return false
            conversations[conversationId] = enabled
            return true
        }
    }

    private val c1 = ChatTarget.Persisted("c1")
    private val c2 = ChatTarget.Persisted("c2")
    private val temp = ChatTarget.Temporary("temp", 1L)
    private val profile = ApiProfile(id = "p1", name = "fixture", baseUrl = "https://chat.example.invalid:443/v1", updatedAt = 42)
    private val recipient = requireNotNull(MemoryRecipient.from(profile,"model-a"))
    private fun run(target: ChatTarget = c1, id: String = "run-1") = RunIdentity(target,id)
    private fun begin(
        controller: MemoryPrivacyController, target: ChatTarget = c1, id: String = "run-1",
        targetRecipient: MemoryRecipient? = recipient, token: String? = "draft-1", search: SearchMode = SearchMode.OFF,
    ) = controller.beginRead(run(target,id),targetRecipient,token,search)
    private fun grant(controller: MemoryPrivacyController) =
        controller.armSensitive(c1,"draft-1",recipient,SearchMode.OFF)

    @Test fun defaultOrdinaryEnabledButSensitiveDenied() {
        val c=MemoryPrivacyController(Store())
        assertTrue(c.globalEnabled()); assertTrue(c.conversationEnabled("c1"))
        val lease=requireNotNull(begin(c))
        assertTrue(lease.mayRead())
        assertFalse(lease.sensitiveGranted)
        assertFalse(lease.maySendSensitive())
    }

    @Test fun temporaryNeverReceivesReadLeaseOrSensitiveGrant() {
        val c=MemoryPrivacyController(Store())
        assertNull(begin(c,temp))
        assertFalse(c.armSensitive(temp,"draft-1",recipient,SearchMode.OFF))
    }

    @Test fun globalOffBlocksAllConversationsAndSurvivesControllerRestart() {
        val s=Store(); val c=MemoryPrivacyController(s)
        assertTrue(c.setGlobalEnabled(false))
        assertNull(begin(c)); assertNull(begin(c,c2))
        assertFalse(MemoryPrivacyController(s).globalEnabled())
        assertNull(begin(MemoryPrivacyController(s)))
    }

    @Test fun conversationOffDoesNotDisableOtherConversation() {
        val s=Store(); val c=MemoryPrivacyController(s)
        assertTrue(c.setConversationEnabled("c1",false))
        assertNull(begin(c))
        assertTrue(requireNotNull(begin(c,c2)).mayRead())
        assertFalse(MemoryPrivacyController(s).conversationEnabled("c1"))
    }

    @Test fun singleGrantIsBoundOnlyToNextExactOrdinarySend() {
        val c=MemoryPrivacyController(Store())
        assertTrue(grant(c))
        assertTrue(c.isArmed(c1,"draft-1",recipient,SearchMode.OFF))
        assertFalse(requireNotNull(begin(c,id="regen",token=null)).sensitiveGranted)
        assertTrue(requireNotNull(begin(c,id="send")).sensitiveGranted)
        assertFalse(c.isArmed(c1,"draft-1",recipient,SearchMode.OFF))
        assertFalse(requireNotNull(begin(c,id="second")).sensitiveGranted)
    }

    @Test fun mismatchedRecipientNeverReceivesGrantAndConsumesSameConversationSend() {
        val replacements=listOf(
            profile.copy(id="p2"),
            profile.copy(protocol=ApiProtocol.ANTHROPIC_MESSAGES),
            profile.copy(baseUrl="https://other.example.invalid/v1"),
            profile.copy(baseUrl="https://chat.example.invalid:8443/v1"),
            profile.copy(updatedAt=43),
        ).map { requireNotNull(MemoryRecipient.from(it,"model-a")) } +
            requireNotNull(MemoryRecipient.from(profile,"model-b"))
        replacements.forEach {
            val c=MemoryPrivacyController(Store()); assertTrue(grant(c))
            assertFalse(requireNotNull(begin(c,targetRecipient=it)).sensitiveGranted)
            assertFalse(requireNotNull(begin(c,id="later")).sensitiveGranted)
        }
    }

    @Test fun grantNeverCrossesConversationOrDraftScopeAndDoesNotPersist() {
        val s=Store(); val c=MemoryPrivacyController(s)
        assertTrue(grant(c))
        assertFalse(requireNotNull(begin(c,c2)).sensitiveGranted)
        assertFalse(requireNotNull(begin(c,id="different-draft",token="draft-2")).sensitiveGranted)
        assertFalse(requireNotNull(begin(c,id="later")).sensitiveGranted)
        assertTrue(grant(c))
        assertFalse(requireNotNull(begin(MemoryPrivacyController(s))).sensitiveGranted)
    }

    @Test fun httpsSearchOffAndNoHostOverrideRequiredForSensitiveGrant() {
        val c=MemoryPrivacyController(Store())
        assertFalse(c.armSensitive(c1,"draft-1",recipient,SearchMode.AUTO))
        assertFalse(c.armSensitive(c1,"draft-1",recipient,SearchMode.ON))
        val clear=requireNotNull(MemoryRecipient.from(profile.copy(baseUrl="http://chat.example.invalid/v1",allowInsecureHttp=true),"model-a"))
        assertFalse(c.armSensitive(c1,"draft-1",clear,SearchMode.OFF))
        val host=requireNotNull(MemoryRecipient.from(profile.copy(customHeaders=mapOf("Host" to "other.example.invalid")),"model-a"))
        assertFalse(c.armSensitive(c1,"draft-1",host,SearchMode.OFF))
        assertTrue(grant(c))
        assertFalse(requireNotNull(begin(c,search=SearchMode.ON)).sensitiveGranted)
    }

    @Test fun offThenOnNeverResurrectsOldReadLease() {
        val c=MemoryPrivacyController(Store())
        val g=requireNotNull(begin(c)); val other=requireNotNull(begin(c,c2))
        assertTrue(c.setConversationEnabled("c1",false))
        assertFalse(g.mayRead()); assertTrue(other.mayRead())
        assertTrue(c.setConversationEnabled("c1",true))
        assertFalse(g.mayRead())
        assertTrue(requireNotNull(begin(c,id="new")).mayRead())
        assertTrue(c.setGlobalEnabled(false))
        assertFalse(other.mayRead())
        assertTrue(c.setGlobalEnabled(true))
        assertFalse(other.mayRead())
    }

    @Test fun sensitiveRevocationDoesNotDestroyOrdinaryReadButBlocksSensitiveAdmission() {
        val c=MemoryPrivacyController(Store()); assertTrue(grant(c))
        val lease=requireNotNull(begin(c)); assertTrue(lease.maySendSensitive())
        val sensitive=lease.requestGuard(true); val normal=lease.requestGuard(false)
        c.revokeSensitive("c1")
        assertTrue(lease.mayRead()); assertFalse(lease.maySendSensitive())
        val url="https://chat.example.invalid/v1/chat/completions".toHttpUrl()
        assertNull(sensitive.admit(profile,"model-a","c1",url) { "opened" })
        assertEquals("ordinary",normal.admit(profile,"model-a","c1",url) { "ordinary" })
    }

    @Test fun restoreRevokesPendingAndActiveSensitiveWithoutResettingLocalOff() {
        val c=MemoryPrivacyController(Store()); assertTrue(grant(c))
        val lease=requireNotNull(begin(c))
        assertTrue(c.armSensitive(c2,"draft-2",recipient,SearchMode.OFF))
        assertTrue(c.setConversationEnabled("unrelated",false))
        c.revokeAllSensitive()
        assertFalse(lease.maySendSensitive())
        assertFalse(c.isArmed(c2,"draft-2",recipient,SearchMode.OFF))
        assertFalse(c.conversationEnabled("unrelated"))
        assertTrue(c.globalEnabled())
    }

    @Test fun actualAdmissionRechecksExactProfileModelConversationAndOrigin() {
        val c=MemoryPrivacyController(Store()); assertTrue(grant(c))
        val guard=requireNotNull(begin(c)).requestGuard(true)
        val valid="https://chat.example.invalid/v1/chat/completions".toHttpUrl()
        val bad="https://other.example.invalid/v1/chat/completions".toHttpUrl()
        assertTrue(guard.allowsSensitive())
        var opens=0
        assertNull(guard.admit(profile,"model-a","c1",bad) { opens++ })
        assertNull(guard.admit(profile.copy(updatedAt=43),"model-a","c1",valid) { opens++ })
        assertNull(guard.admit(profile,"model-b","c1",valid) { opens++ })
        assertNull(guard.admit(profile,"model-a","c2",valid) { opens++ })
        assertEquals(0,opens)
        assertNotNull(guard.admit(profile,"model-a","c1",valid) { ++opens })
        assertEquals(1,opens)
    }

    @Test fun noGrantCannotManufactureSensitiveRequestGuard() {
        val c=MemoryPrivacyController(Store())
        val guard=requireNotNull(begin(c)).requestGuard(true)
        assertFalse(guard.allowsSensitive())
        assertNull(guard.admit(profile,"model-a","c1","https://chat.example.invalid/v1".toHttpUrl()) { 1 })
    }

    @Test fun failedDisablePersistenceStillPreventsLiveDisclosureAndFailedEnableDoesNotGrant() {
        val s=Store(); val c=MemoryPrivacyController(s)
        val lease=requireNotNull(begin(c))
        s.failWrites=true
        assertFalse(c.setGlobalEnabled(false))
        assertFalse(lease.mayRead()); assertNull(begin(c))
        assertFalse(c.setGlobalEnabled(true)); assertNull(begin(c))
    }

    @Test fun realAdmissionOpenerAndRevocationAreOrderedAndFutureOpenerBlocked() {
        val c=MemoryPrivacyController(Store()); assertTrue(grant(c))
        val guard=requireNotNull(begin(c)).requestGuard(true)
        val url="https://chat.example.invalid/v1".toHttpUrl()
        val started=CountDownLatch(1); val continueOpen=CountDownLatch(1)
        val revokeStarted=CountDownLatch(1); val revokeDone=CountDownLatch(1)
        val opens=AtomicInteger()
        val executor=Executors.newFixedThreadPool(2)
        try {
            val open=executor.submit<Int?> {
                guard.admit(profile,"model-a","c1",url) {
                    started.countDown()
                    check(continueOpen.await(3,TimeUnit.SECONDS))
                    opens.incrementAndGet()
                }
            }
            assertTrue(started.await(3,TimeUnit.SECONDS))
            val revoke=executor.submit {
                revokeStarted.countDown()
                c.revokeSensitive("c1")
                revokeDone.countDown()
            }
            assertTrue(revokeStarted.await(3,TimeUnit.SECONDS))
            try {
                assertFalse("Revocation must not interleave inside the actual unopened gate",revokeDone.await(100,TimeUnit.MILLISECONDS))
            } finally {
                continueOpen.countDown()
            }
            assertEquals(1,open.get(3,TimeUnit.SECONDS))
            revoke.get(3,TimeUnit.SECONDS)
            assertNull(guard.admit(profile,"model-a","c1",url) { opens.incrementAndGet() })
            assertEquals(1,opens.get())
        } finally {
            continueOpen.countDown()
            executor.shutdownNow()
        }
    }
}
