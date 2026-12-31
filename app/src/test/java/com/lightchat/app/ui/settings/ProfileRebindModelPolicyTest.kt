package com.lightchat.app.ui.settings

import com.lightchat.app.data.db.ProfileCredentialPolicy
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import org.junit.Assert.*
import org.junit.Test

class ProfileRebindModelPolicyTest {
    private val saved=ApiProfile(id="p",name="Saved",baseUrl="https://api.example.test/v1",
        defaultModelId="inherited-remote",hasApiKey=true,updatedAt=10L)
    private val changed=saved.copy(protocol=ApiProtocol.OPENAI_RESPONSES)
    @Test fun sameOriginPathChangeDoesNotInvalidateRemoteDirectoryOrDefault() {
        val next=saved.copy(baseUrl="https://api.example.test/v2")
        assertFalse(ProfileCredentialPolicy.shouldInvalidateRemoteModels(saved,next))
        assertEquals(saved.defaultModelId,ProfileCredentialPolicy.defaultModelAfterRebind(saved,next,true,false))
    }
    @Test fun changedBindingInvalidatesRemoteDirectoryAndInheritedRemoteDefault() {
        assertTrue(ProfileCredentialPolicy.shouldInvalidateRemoteModels(saved,changed))
        assertNull(ProfileCredentialPolicy.defaultModelAfterRebind(saved,changed,true,false))
    }
    @Test fun explicitSameDefaultAfterRebindRetainsIdWithoutOldRemoteCapabilities() {
        assertTrue(ProfileCredentialPolicy.shouldInvalidateRemoteModels(saved,changed))
        assertEquals(saved.defaultModelId,ProfileCredentialPolicy.defaultModelAfterRebind(saved,changed,true,true))
    }
    @Test fun previouslyManualDefaultRemainsUsableWhenChangingBinding() {
        assertEquals(saved.defaultModelId,ProfileCredentialPolicy.defaultModelAfterRebind(saved,changed,false,false))
    }
    @Test fun differentDefaultRemainsAsUserChoiceWhenChangingBinding() {
        val next=changed.copy(defaultModelId="new-model")
        assertEquals("new-model",ProfileCredentialPolicy.defaultModelAfterRebind(saved,next,true,false))
    }
    @Test fun creatingNewProfileDoesNotInvalidateAndKeepsDefault() {
        assertFalse(ProfileCredentialPolicy.shouldInvalidateRemoteModels(null,changed))
        assertEquals(changed.defaultModelId,ProfileCredentialPolicy.defaultModelAfterRebind(null,changed,false,false))
    }
}
