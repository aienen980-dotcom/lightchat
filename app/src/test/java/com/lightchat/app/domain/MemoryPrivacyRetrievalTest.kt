package com.lightchat.app.domain

import com.lightchat.app.model.*
import org.junit.Assert.*
import org.junit.Test

class MemoryPrivacyRetrievalTest {
    private val scopes=MemoryRetrieval.scopesFor("c1","p1")
    private fun m(id:String,content:String,sensitivity:MemorySensitivity=MemorySensitivity.NORMAL,
                  pinned:Boolean=false,scope:MemoryScope=MemoryScope.GLOBAL,scopeId:String="",
                  status:MemoryStatus=MemoryStatus.ACTIVE,validUntil:Long?=null) = MemoryItem(
        id=id, scope=scope, scopeId=scopeId, category=MemoryCategory.FACT,
        content=content, confidence=.9, importance=4, sensitivity=sensitivity,
        createdAt=1L, updatedAt=1L, status=status, pinned=pinned, validUntil=validUntil,
    )

    @Test fun defaultSensitiveAndEvenPinnedSensitiveNeverSelectedOrConsumeBudget() {
        val hidden=m("s","project sensitive memory",MemorySensitivity.SENSITIVE,pinned=true)
        val normal=m("n","project public memory")
        val result=MemoryRetrieval.select(scopes,listOf(hidden,normal),"project",100L,maxItems=1)
        assertEquals(listOf("n"),result.map { it.id })
    }

    @Test fun directFormatterDoesNotExposeSensitiveWithoutExplicitAuthorization() {
        val only=m("s","private fact",MemorySensitivity.SENSITIVE,pinned=true)
        assertNull(MemoryRetrieval.formatPrompt(listOf(only),false))
        val normal=m("n","visible fact")
        val rendered=requireNotNull(MemoryRetrieval.formatPrompt(listOf(only,normal),false))
        assertTrue(rendered.contains("visible fact"))
        assertFalse(rendered.contains("private fact"))
    }

    @Test fun explicitGrantStillPreservesScopeActiveExpiryPinAndHardLimit() {
        val hidden=m("s","project private fact",MemorySensitivity.SENSITIVE,pinned=true,scope=MemoryScope.CONVERSATION,scopeId="c1")
        val normal=m("n","project public fact")
        val wrong=m("wrong","project other",MemorySensitivity.SENSITIVE,pinned=true,scope=MemoryScope.CONVERSATION,scopeId="c2")
        val archived=m("archive","project archived",MemorySensitivity.SENSITIVE,pinned=true,status=MemoryStatus.ARCHIVED)
        val expired=m("expired","project expired",MemorySensitivity.SENSITIVE,pinned=true,validUntil=99)
        val allowed=MemoryRetrieval.select(scopes,listOf(hidden,normal,wrong,archived,expired),"project",100L,maxItems=2,allowSensitive=true)
        assertEquals(listOf("s","n"),allowed.map{it.id})
        val prompt=requireNotNull(MemoryRetrieval.formatPrompt(allowed,false,allowSensitive=true))
        assertTrue(prompt.contains("project private fact"))
        assertFalse(prompt.contains("project other"))
        val cost=ContextBudget.estimateTokens(requireNotNull(MemoryRetrieval.formatPrompt(listOf(hidden),false,allowSensitive=true)))
        assertTrue(MemoryRetrieval.select(scopes,listOf(hidden),"project",100L,maxItems=1,maxTokens=cost-1,allowSensitive=true).isEmpty())
    }

    @Test fun normalAndPersonalBehaviorPreservedWhileCredentialLikeOldRowsAreNeverExported() {
        val credential=m("key","project api_key = sk-synthetic123456789012345",pinned=true)
        val personal=m("p","project favorite",MemorySensitivity.PERSONAL)
        val normal=m("n","project public")
        val items=MemoryRetrieval.select(scopes,listOf(credential,personal,normal),"project",100L,maxItems=4)
        assertEquals(setOf("p","n"),items.map{it.id}.toSet())
        val prompt=requireNotNull(MemoryRetrieval.formatPrompt(listOf(credential,personal,normal),false,allowSensitive=true))
        assertFalse(prompt.contains("sk-synthetic"))
        assertTrue(prompt.contains("project favorite"))
    }

    @Test fun explicitFalseCannotBeOverriddenByPinnedMemory() {
        val hidden=m("s","project secret note",MemorySensitivity.SENSITIVE,pinned=true)
        assertTrue(MemoryRetrieval.select(scopes,listOf(hidden),"project",100L,allowSensitive=false).isEmpty())
        assertNull(MemoryRetrieval.formatPrompt(listOf(hidden),true,allowSensitive=false))
    }
}
