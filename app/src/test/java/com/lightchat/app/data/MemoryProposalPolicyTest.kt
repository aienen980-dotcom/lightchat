package com.lightchat.app.data

import com.lightchat.app.model.*
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import org.junit.Assert.*
import org.junit.Test

class MemoryProposalPolicyTest {
    private val identity = RunIdentity(ChatTarget.Persisted("c"),"assistant")
    private val user = MessageNode("user","c",null,Role.USER,"User says: favorite tea.",createdAt=4,updatedAt=5)
    private val create = """{"operation":"CREATE","category":"FACT","content":"favorite tea","source_quote":"favorite tea"}"""

    @Test fun strictCreateRequiresExactQuoteAndNoExtraFields() {
        val request = requireNotNull(MemoryProposalRequest.parse(create))
        assertEquals(MemoryProposalOperation.CREATE,request.operation)
        assertEquals("favorite tea",request.content)
        assertNull(request.targetRef)
        val source=requireNotNull(MemoryProposalSource.fromCommittedUser(identity,user))
        assertTrue(MemoryProposalPolicy.validatesSource(identity,source.messageId,source.revisionHash,
            user,request.content,request.sourceQuote))
        assertFalse(MemoryProposalPolicy.validatesSource(identity,source.messageId,source.revisionHash,
            user,"not in quote",request.sourceQuote))
        assertFalse(MemoryProposalPolicy.validatesSource(identity,source.messageId,source.revisionHash,
            user.copy(content="User says: favorite tea, changed."),request.content,request.sourceQuote))
        assertFalse(MemoryProposalPolicy.validatesSource(identity,source.messageId,source.revisionHash,
            user.copy(updatedAt=6),request.content,request.sourceQuote))
    }

    @Test fun duplicateIncludingEscapedMemberUnknownScopeAndWrongTypesRejected() {
        for (raw in listOf(
            create.replace("\"category\":\"FACT\"","\"category\":\"FACT\",\"category\":\"EVENT\""),
            create.replace("\"category\":\"FACT\"","\"category\":\"FACT\",\"categ\\u006fry\":\"EVENT\""),
            create.replace("\"category\":\"FACT\"","\"category\":\"FACT\",\"scope\":\"GLOBAL\""),
            create.replace("\"category\":\"FACT\"","\"category\":\"FACT\",\"confidence\":\"1\""),
            create.replace("\"category\":\"FACT\"","\"category\":true"),
            create.dropLast(1)+",}",
            create + " x",
            create.replace("favorite tea\",\"source_quote","generated claim\",\"source_quote"),
        )) assertNull(raw,MemoryProposalRequest.parse(raw))
    }

    @Test fun updateRequiresReferenceCreateForbidsItAndNoDelete() {
        val update=create.replace("CREATE","UPDATE").dropLast(1)+""","target_ref":"m_opaque"}"""
        assertEquals("m_opaque",MemoryProposalRequest.parse(update)?.targetRef)
        assertNull(MemoryProposalRequest.parse(create.replace("CREATE","UPDATE")))
        assertNull(MemoryProposalRequest.parse(update.replace("UPDATE","CREATE")))
        assertNull(MemoryProposalRequest.parse(update.replace("UPDATE","DELETE")))
        assertNull(MemoryProposalRequest.parse(update.replace("m_opaque","../../raw-id")))
    }

    @Test fun userSourceMustBeActualOwnedTextAndCredentialFree() {
        assertNull(MemoryProposalSource.fromCommittedUser(RunIdentity(ChatTarget.Temporary("temp",1L),"a"),user))
        assertNull(MemoryProposalSource.fromCommittedUser(identity,user.copy(role=Role.ASSISTANT)))
        assertNull(MemoryProposalSource.fromCommittedUser(identity,user.copy(status=MessageStatus.STREAMING)))
        assertNull(MemoryProposalSource.fromCommittedUser(identity,user.copy(conversationId="other")))
        assertNull(MemoryProposalSource.fromCommittedUser(identity,user.copy(attachmentIds=listOf("external"))))
        assertNull(MemoryProposalSource.fromCommittedUser(identity,user.copy(content="password: examplePassword")))
        assertNull(MemoryProposalSource.fromCommittedUser(identity,user.copy(content="x".repeat(20001))))
        val source=requireNotNull(MemoryProposalSource.fromCommittedUser(identity,user))
        assertFalse(MemoryProposalPolicy.validatesSource(identity,"other",source.revisionHash,user,"favorite tea","favorite tea"))
    }

    @Test fun credentialsOversizeUnpairedSurrogateAndNonExactQuoteRejected() {
        val credential=create.replace("favorite tea","password: examplePassword")
        assertNull(MemoryProposalRequest.parse(credential))
        assertNull(MemoryProposalRequest.parse(create.replace("favorite tea","x".repeat(801))))
        assertNull(MemoryProposalRequest.parse(create.replace("favorite tea","\\uD800")))
        val source=requireNotNull(MemoryProposalSource.fromCommittedUser(identity,user))
        assertFalse(MemoryProposalPolicy.validatesSource(identity,source.messageId,source.revisionHash,
            user,"Favorite tea","Favorite tea"))
        assertFalse(MemoryProposalPolicy.validatesSource(identity,source.messageId,source.revisionHash,
            user,"favorite tea.","favorite t"))
    }

    @Test fun scopeLocalDedupAndExpiryAndToolResultNeverClaimMemoryStored() {
        assertEquals(MemoryProposalPolicy.dedupKey("u",MemoryProposalOperation.CREATE,"Tea",null),
            MemoryProposalPolicy.dedupKey("u",MemoryProposalOperation.CREATE,"tea ",null))
        assertNotEquals(MemoryProposalPolicy.dedupKey("u",MemoryProposalOperation.CREATE,"Tea",null),
            MemoryProposalPolicy.dedupKey("other",MemoryProposalOperation.CREATE,"Tea",null))
        assertTrue(MemoryProposalPolicy.activeAt(1,10,9))
        assertFalse(MemoryProposalPolicy.activeAt(1,10,10))
        assertFalse(MemoryProposalPolicy.activeAt(1,10,0))
        val result=MemoryProposalToolResult.Pending("p_local_receipt").wireContent()
        assertTrue(result.contains("\"status\":\"pending_review\""))
        assertTrue(result.contains("\"stored_as_memory\":false"))
        assertFalse(result.contains("favorite tea"))
        assertTrue(MemoryProposalToolResult.Denied.wireContent().contains("\"status\":\"denied\""))
    }
}
