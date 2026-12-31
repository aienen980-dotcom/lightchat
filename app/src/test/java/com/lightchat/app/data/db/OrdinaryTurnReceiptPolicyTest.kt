package com.lightchat.app.data.db

import com.lightchat.app.data.OrdinaryTurnCommitFailure
import com.lightchat.app.data.OrdinaryTurnCommitResult
import com.lightchat.app.data.OrdinaryTurnOperation
import com.lightchat.app.data.OrdinaryTurnPlan
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import org.junit.Assert.*
import org.junit.Test

class OrdinaryTurnReceiptPolicyTest {
    private class Fixture(create:Boolean=true) {
        val conversation=Conversation("c","private-title-fixture",1,2,if(create)null else "old-leaf","profile","model")
        val attachment=Attachment("att","c","u","file.jpg","image/jpeg",5,"private-path-fixture",5)
        val user=MessageNode("u","c",conversation.activeLeafId,Role.USER,"private-user-fixture",
            createdAt=3,updatedAt=4,attachmentIds=listOf("att"))
        val assistant=MessageNode("a","c","u",Role.ASSISTANT,modelId="model",profileId="profile",
            status=MessageStatus.PENDING,createdAt=5,updatedAt=6)
        val plan=OrdinaryTurnPlan("attempt",OrdinaryTurnOperation.SEND,conversation,create,user,assistant,
            listOf(attachment),10)
        val rows=OrdinaryTurnStoredRows(
            RecordMapping.toConversationRecord(conversation.copy(activeLeafId="a",updatedAt=10)),
            RecordMapping.toMessageRecord(user),RecordMapping.toMessageRecord(assistant),
            listOf(RecordMapping.toAttachmentRecord(attachment)),
        )
        fun inspect(rows:OrdinaryTurnStoredRows=this.rows)=OrdinaryTurnReceiptPolicy.inspect(plan,rows)
        fun exact():OrdinaryTurnReadback.Exact {
            val result=inspect()
            assertTrue(result is OrdinaryTurnReadback.Exact)
            return result as OrdinaryTurnReadback.Exact
        }
    }

    @Test fun exactRawTurnAndEndConfirmationProduceFreshReceiptOnce() {
        val f=Fixture()
        val exact=f.exact()
        assertEquals("attempt",exact.receipt.attemptId)
        assertEquals("a",exact.receipt.assistantMessageId)
        assertEquals("u",exact.receipt.userMessageId)
        assertEquals("a",exact.receipt.conversation.activeLeafId)
        assertEquals(listOf("att"),exact.receipt.committedAttachmentIds)
        assertEquals(OrdinaryTurnCommitResult.Committed(exact.receipt,true),
            OrdinaryTurnReceiptPolicy.confirmedCommit(exact,true,true))
    }

    @Test fun aReadInsideWriterDoesNotProveCommitUntilMarkAndEndBothSucceeded() {
        val exact=Fixture().exact()
        assertNull(OrdinaryTurnReceiptPolicy.confirmedCommit(exact,false,true))
        assertNull(OrdinaryTurnReceiptPolicy.confirmedCommit(exact,true,false))
        assertNull(OrdinaryTurnReceiptPolicy.confirmedCommit(OrdinaryTurnReadback.Unknown,true,true))
        assertNull(OrdinaryTurnReceiptPolicy.confirmedCommit(null,true,true))
    }

    @Test fun partialUserOnlyOrWrongLeafNeverYieldsDurableTurnReceipt() {
        val f=Fixture()
        assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(assistant=null)))
        assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(
            conversation=f.rows.conversation!!.copy(activeLeafId="other"))))
        assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(
            conversation=f.rows.conversation!!.copy(updatedAt=9))))
    }

    @Test fun actualAssistantRawRoleStatusAndOwnerMustMatchNeverDisplayFallback() {
        val f=Fixture()
        val a=f.rows.assistant!!
        for (bad in listOf(a.copy(role="UNKNOWN"),a.copy(status="UNKNOWN"),
            a.copy(conversationId="foreign"),a.copy(parentId="other"),a.copy(content="already generated"))) {
            assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(assistant=bad)))
        }
    }

    @Test fun actualUserRevisionAttachmentJsonAndOwnerMustMatchExactRawRecord() {
        val f=Fixture()
        val u=f.rows.newUser!!
        for (bad in listOf(u.copy(content="changed"),u.copy(updatedAt=99),u.copy(role="UNKNOWN"),
            u.copy(attachmentIdsJson="not-json"),u.copy(conversationId="foreign"))) {
            assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(newUser=bad)))
        }
    }

    @Test fun missingExtraDuplicateOrCrossOwnerAttachmentRowsAreNotAnExactReceipt() {
        val f=Fixture()
        val a=f.rows.relatedAttachments.single()
        for (rows in listOf(emptyList(),listOf(a,a),listOf(a,a.copy(id="extra")),
            listOf(a.copy(conversationId="wrong")),listOf(a.copy(localPath="changed")))) {
            assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(relatedAttachments=rows)))
        }
    }

    @Test fun createdConversationIdentityMustNotAliasExistingUnrelatedRow() {
        val f=Fixture()
        val c=f.rows.conversation!!
        assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(conversation=c.copy(createdAt=99))))
        assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(conversation=c.copy(title="other-title"))))
        assertEquals(OrdinaryTurnReadback.Unknown,f.inspect(f.rows.copy(conversation=c.copy(id="other"))))
    }

    @Test fun knownAbsentExistingTurnAndCleanNewBirthAreDistinctFromPartialRows() {
        val existing=Fixture(false)
        assertEquals(OrdinaryTurnReadback.Absent,existing.inspect(existing.rows.copy(
            conversation=RecordMapping.toConversationRecord(existing.conversation),
            newUser=null,assistant=null,relatedAttachments=emptyList())))
        assertEquals(OrdinaryTurnReadback.Unknown,existing.inspect(existing.rows.copy(
            newUser=null,assistant=null,relatedAttachments=emptyList()))) // leaf points at missing attempted assistant
        val fresh=Fixture()
        assertEquals(OrdinaryTurnReadback.Absent,fresh.inspect(OrdinaryTurnStoredRows(null,null,null,emptyList())))
        assertEquals(OrdinaryTurnReadback.Unknown,fresh.inspect(fresh.rows.copy(
            newUser=null,assistant=null,relatedAttachments=emptyList())))
        assertEquals(OrdinaryTurnReadback.Unknown,fresh.inspect(OrdinaryTurnStoredRows(null,null,null,fresh.rows.relatedAttachments)))
    }

    @Test fun recoveredExactDurableRowsNeverAuthorizeAutomaticHttp() {
        val f=Fixture()
        assertEquals(OrdinaryTurnCommitResult.Committed(f.exact().receipt,false),
            OrdinaryTurnReceiptPolicy.afterFailure(f.plan,f.rows,OrdinaryTurnCommitFailure.SAVE_FAILED))
    }

    @Test fun unavailableOrPartialReadbackIsIndeterminateNotAClaimOfRollback() {
        val f=Fixture()
        assertEquals(OrdinaryTurnCommitResult.Indeterminate,
            OrdinaryTurnReceiptPolicy.afterFailure(f.plan,null,OrdinaryTurnCommitFailure.SAVE_FAILED))
        assertEquals(OrdinaryTurnCommitResult.Indeterminate,
            OrdinaryTurnReceiptPolicy.afterFailure(f.plan,f.rows.copy(assistant=null),OrdinaryTurnCommitFailure.SAVE_FAILED))
    }

    @Test fun verifiedAbsenceCanReportOriginalFailureWithoutFabricatedReceipt() {
        val f=Fixture()
        assertEquals(OrdinaryTurnCommitResult.Rejected(OrdinaryTurnCommitFailure.CONFLICT),
            OrdinaryTurnReceiptPolicy.afterFailure(f.plan,OrdinaryTurnStoredRows(null,null,null,emptyList()),
                OrdinaryTurnCommitFailure.CONFLICT))
    }

    @Test fun diagnosticStringsNeverExposeUserContentPrivatePathsOrTitles() {
        val f=Fixture()
        val receipt=f.exact().receipt
        val step=OrdinaryTurnSql.batches(f.plan).single().first { it.label=="insert-user" }
        val attachment=OrdinaryTurnSql.batches(f.plan).single().first { it.label.startsWith("insert-attachment") }
        val rendered=listOf(f.plan,step,attachment,f.rows,receipt).joinToString("\n")
        for (secret in listOf("private-user-fixture","private-path-fixture","private-title-fixture")) {
            assertFalse("diagnostics must not contain protected fixture data",rendered.contains(secret))
        }
    }

    @Test fun regenerationReceiptNamesExistingParentWithoutCreatingNewUser() {
        val f=Fixture(false)
        val oldReply=MessageNode("old-leaf","c","u",Role.ASSISTANT,"old reply")
        val plan=f.plan.copy(operation=OrdinaryTurnOperation.REGENERATE,newUser=null,attachments=emptyList(),source=oldReply)
        val rows=f.rows.copy(newUser=null,relatedAttachments=emptyList())
        val read=OrdinaryTurnReceiptPolicy.inspect(plan,rows)
        assertTrue(read is OrdinaryTurnReadback.Exact)
        val receipt=(read as OrdinaryTurnReadback.Exact).receipt
        assertEquals("u",receipt.userMessageId)
        assertTrue(receipt.committedAttachmentIds.isEmpty())
    }
}
