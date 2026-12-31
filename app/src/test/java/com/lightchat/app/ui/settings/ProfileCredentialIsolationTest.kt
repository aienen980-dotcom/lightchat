package com.lightchat.app.ui.settings

import com.lightchat.app.data.db.ApiProfileRecord
import com.lightchat.app.data.db.ProfileChangedException
import com.lightchat.app.data.db.ProfileCredentialBindingException
import com.lightchat.app.data.db.ProfileCredentialPolicy
import com.lightchat.app.data.db.RecordMapping
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** All credentials and endpoints here are synthetic; no external request is issued. */
class ProfileCredentialIsolationTest {
    private val oldKey = "synthetic-profile-key-A"
    private val newKey = "synthetic-profile-key-B"
    private val oldHeaders = mapOf("Authorization" to "synthetic-header", "X-Tenant-Token" to "synthetic-tenant",
        "X-Title" to "LightChat")
    private val saved = ApiProfile(id="p1", name="Work", baseUrl="https://api.example.test/v1",
        hasApiKey=true, customHeaders=oldHeaders, defaultModelId="m", createdAt=1, updatedAt=10)
    private val decrypted = saved.copy(apiKey=oldKey)
    private fun input(baseUrl: String = saved.baseUrl, protocol: ApiProtocol = saved.protocol,
        key: String = "", clear: Boolean = false, name: String = saved.name,
        model: String = saved.defaultModelId.orEmpty(), allowHttp: Boolean = false) =
        ProfileFormInput(name=name, baseUrl=baseUrl, apiKey=key, clearSavedKey=clear,
            protocol=protocol, defaultModelId=model, allowInsecureHttp=allowHttp)
    private val row get() = RecordMapping.toApiProfileRecord(saved, saved.id, "synthetic-ciphertext", 1, 10)

    @Test fun sameOriginCanonicalHostDefaultPortAndPathPreserveKeyAndHeaders() {
        val request = input("HTTPS://API.EXAMPLE.TEST:443/v2")
        val effective = ProfileTestOverlay.overlay(decrypted, request, "")
        assertEquals(oldKey, effective.apiKey)
        assertEquals(oldHeaders, effective.customHeaders)
        val mapped = ProfileFormMapper.toProfile(saved, request)
        val stored = ProfileCredentialPolicy.resolveWrite(row, mapped, null, false) { error("unexpected encrypt") }
        assertEquals("synthetic-ciphertext", stored.ciphertext)
        assertEquals(oldHeaders, stored.headers)
    }

    @Test fun crossHostBlankCannotReuseCredential() {
        assertThrows(ProfileCredentialBindingException::class.java) {
            ProfileTestOverlay.overlay(decrypted, input("https://other.example.test"), "")
        }
    }

    @Test fun sameHostDifferentPortCannotReuseCredential() {
        assertThrows(ProfileCredentialBindingException::class.java) {
            ProfileTestOverlay.overlay(decrypted, input("https://api.example.test:8443/v1"), "")
        }
    }

    @Test fun downgradeToHttpCannotReuseCredentialEvenWhenAllowed() {
        assertThrows(ProfileCredentialBindingException::class.java) {
            ProfileTestOverlay.overlay(decrypted, input("http://api.example.test/v1", allowHttp=true), "")
        }
    }

    @Test fun protocolChangeAtSameOriginCannotReuseCredential() {
        assertThrows(ProfileCredentialBindingException::class.java) {
            ProfileTestOverlay.overlay(decrypted, input(protocol=ApiProtocol.ANTHROPIC_MESSAGES), "")
        }
    }

    @Test fun crossOriginExplicitReplacementUsesOnlyNewKeyAndNoOldHeaders() {
        val changed=input("https://other.example.test", key=newKey)
        val effective=ProfileTestOverlay.overlay(decrypted,changed,newKey)
        assertEquals(newKey,effective.apiKey)
        assertTrue(effective.customHeaders.isEmpty())
        assertTrue(ProfileFormMapper.toProfile(saved,changed).customHeaders.isEmpty())
    }

    @Test fun crossProtocolClearUsesNoOldKeyOrHeaders() {
        val changed=input(protocol=ApiProtocol.GEMINI_GENERATE_CONTENT,clear=true)
        val effective=ProfileTestOverlay.overlay(decrypted,changed,"")
        assertNull(effective.apiKey)
        assertFalse(effective.hasApiKey)
        assertTrue(effective.customHeaders.isEmpty())
    }

    @Test fun headerOnlyConnectionDoesNotForwardUnknownOldHeaders() {
        val headerOnly=decrypted.copy(apiKey=null,hasApiKey=false)
        val effective=ProfileTestOverlay.overlay(headerOnly,input("https://other.example.test"),"")
        assertTrue(effective.customHeaders.isEmpty())
        assertNull(effective.apiKey)
    }

    @Test fun repositoryRejectsCrossBindingBeforeEncryptionOrOldCiphertextReuse() {
        val changed=saved.copy(baseUrl="https://other.example.test")
        assertThrows(ProfileCredentialBindingException::class.java) {
            ProfileCredentialPolicy.resolveWrite(row, changed, null, false) { error("unexpected encrypt") }
        }
    }

    @Test fun whitespaceReplacementDoesNotBypassRepositoryBindingCheck() {
        assertThrows(ProfileCredentialBindingException::class.java) {
            ProfileCredentialPolicy.resolveWrite(row, saved.copy(protocol=ApiProtocol.OPENAI_RESPONSES), "  ", false) {
                error("blank key must not be encrypted")
            }
        }
    }

    @Test fun repositoryReplacementDropsAllCarriedHeadersAndEncryptsOnlyNewKey() {
        var encrypted=""
        val result=ProfileCredentialPolicy.resolveWrite(row,saved.copy(baseUrl="https://other.example.test"),newKey,false) {
            encrypted=it; "synthetic-new-ciphertext"
        }
        assertEquals(newKey,encrypted)
        assertEquals("synthetic-new-ciphertext",result.ciphertext)
        assertTrue(result.headers.isEmpty())
    }

    @Test fun repositoryExplicitClearDropsOldCiphertextAndHeadersAcrossProtocol() {
        val result=ProfileCredentialPolicy.resolveWrite(row,saved.copy(protocol=ApiProtocol.OPENAI_RESPONSES),null,true) {
            error("unexpected encrypt")
        }
        assertNull(result.ciphertext)
        assertTrue(result.headers.isEmpty())
    }

    @Test fun blockedDraftIsRejectedBeforeDecryptAndBeforeNetworkUse() = runBlocking {
        var decryptCalls=0
        var dispatchCalls=0
        try {
            ProfileNetworkResolver.resolve(saved,input("https://other.example.test"),
                readMetadata={saved},readNetwork={decryptCalls++;decrypted})
            dispatchCalls++
            fail("Cross-binding reuse must be rejected")
        } catch (_: ProfileCredentialBindingException) {}
        assertEquals(0,decryptCalls)
        assertEquals(0,dispatchCalls)
    }

    @Test fun replacementDraftSkipsOldKeyDecryptionAndDispatchesNewKeyOnly() = runBlocking {
        var decryptCalls=0
        val effective=ProfileNetworkResolver.resolve(saved,input("https://other.example.test",key=newKey),
            readMetadata={saved},readNetwork={decryptCalls++;decrypted})
        assertEquals(0,decryptCalls)
        assertEquals(newKey,effective.apiKey)
        assertTrue(effective.customHeaders.isEmpty())
    }

    @Test fun sameBindingDraftUsesSavedKeyAndPreservesHeaders() = runBlocking {
        var decryptCalls=0
        val effective=ProfileNetworkResolver.resolve(saved,input(),readMetadata={saved},
            readNetwork={decryptCalls++;decrypted})
        assertEquals(1,decryptCalls)
        assertEquals(oldKey,effective.apiKey)
        assertEquals(oldHeaders,effective.customHeaders)
    }

    @Test fun changedStoredMetadataDuringDecryptDoesNotEscapeResolver() = runBlocking {
        try {
            ProfileNetworkResolver.resolve(saved,input(),readMetadata={saved},
                readNetwork={decrypted.copy(updatedAt=11,baseUrl="https://other.example.test")})
            fail("A rebound credential must not escape the resolver")
        } catch (_: ProfileChangedException) {}
    }

    @Test fun fetchRequiresSavedFullFormAndNoNewKeyOrClear() {
        assertFalse(ProfileFetchRules.requiresSave(saved,input()))
        for (draft in listOf(input("https://other.example.test"),input("https://api.example.test/v2"),
            input(protocol=ApiProtocol.OPENAI_RESPONSES),input(key=newKey),input(clear=true),
            input(name="Renamed"),input(model="m2"))) {
            assertTrue(ProfileFetchRules.requiresSave(saved,draft))
        }
        assertTrue(ProfileFetchRules.requiresSave(null,input()))
    }

    @Test fun staleFetchedResponseCannotChangeModelsOrDefaultForReboundProfile() {
        assertTrue(ProfileCredentialPolicy.canCommitFetch(saved,saved))
        assertFalse(ProfileCredentialPolicy.canCommitFetch(saved,saved.copy(baseUrl="https://other.example.test",updatedAt=11)))
        assertFalse(ProfileCredentialPolicy.canCommitFetch(saved,saved.copy(protocol=ApiProtocol.OPENAI_RESPONSES,updatedAt=11)))
        assertFalse(ProfileCredentialPolicy.canCommitFetch(saved,saved.copy(updatedAt=11)))
        assertFalse(ProfileCredentialPolicy.canCommitFetch(saved,null))
    }

    @Test fun versionMovesForwardEvenIfWallClockStalledOrReversed() {
        assertEquals(10L,ProfileCredentialPolicy.nextVersion(10,null))
        assertEquals(11L,ProfileCredentialPolicy.nextVersion(10,10))
        assertEquals(11L,ProfileCredentialPolicy.nextVersion(3,10))
        assertEquals(20L,ProfileCredentialPolicy.nextVersion(20,10))
    }

    @Test fun savedFormStateContainsNoSyntheticPlaintextAndRetainsNonSecretFields() {
        val raw=input(key=oldKey)
        val state=ProfileSavedFormState.encode(raw,false)
        assertFalse(state.containsKey("profile_edit.api_key"))
        assertFalse(state.values.any { it == oldKey })
        assertEquals(true,state[ProfileSavedFormState.NEEDS_KEY_REENTRY])
        assertEquals(raw.name,state[ProfileSavedFormState.NAME])
        assertEquals(raw.baseUrl,state[ProfileSavedFormState.BASE_URL])
        assertEquals(raw.protocol.name,state[ProfileSavedFormState.PROTOCOL])
        assertEquals(true,ProfileSavedFormState.encode(input(),true)[ProfileSavedFormState.NEEDS_KEY_REENTRY])
        assertEquals(false,ProfileSavedFormState.encode(input(),false)[ProfileSavedFormState.NEEDS_KEY_REENTRY])
    }
}
