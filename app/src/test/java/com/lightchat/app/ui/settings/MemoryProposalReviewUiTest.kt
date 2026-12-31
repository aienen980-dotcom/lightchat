package com.lightchat.app.ui.settings

import com.lightchat.app.data.MemoryProposal
import com.lightchat.app.data.MemoryProposalOperation
import com.lightchat.app.data.MemoryProposalPage
import com.lightchat.app.data.MemoryProposalReviewResult
import com.lightchat.app.data.MemoryProposalState
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemorySensitivity
import org.junit.Assert.*
import org.junit.Test

class MemoryProposalReviewUiTest {
    private val now=2000L
    private val create=MemoryProposal("p",MemoryProposalOperation.CREATE,MemoryProposalState.PENDING_REVIEW,
        "conv","source","user fact","user fact",MemoryCategory.FACT,1000L,4000L,
        sourceProfileId="profile",sourceModelId="model")
    private val update=create.copy(id="u",operation=MemoryProposalOperation.UPDATE,
        targetMemoryId="target",targetVersion=3,targetContent="previous fact",minimumSensitivity=MemorySensitivity.PERSONAL)

    private fun pageSession(vararg items:MemoryProposal):MemoryProposalReviewUiSession {
        val session=MemoryProposalReviewUiSession()
        val ticket=session.beginLoad()
        assertNotNull(ticket)
        assertTrue(session.acceptLoad(ticket!!,MemoryProposalPage(items.toList())))
        return session
    }

    @Test fun pendingCreateRequiresExplicitReviewAndStartsWithSensitiveDefault() {
        val actions=MemoryProposalReviewRules.actions(create,now)
        assertTrue(actions.approve)
        assertTrue(actions.reject)
        assertEquals(listOf(MemorySensitivity.NORMAL,MemorySensitivity.PERSONAL,MemorySensitivity.SENSITIVE),actions.sensitivityChoices)
        assertEquals(MemorySensitivity.SENSITIVE,actions.defaultSensitivity)
    }

    @Test fun pendingUpdateShowsRealTargetAndCannotChooseBelowItsOriginalSensitivity() {
        val actions=MemoryProposalReviewRules.actions(update,now)
        assertTrue(actions.approve)
        assertTrue(actions.reject)
        assertEquals(listOf(MemorySensitivity.PERSONAL,MemorySensitivity.SENSITIVE),actions.sensitivityChoices)
        assertEquals(MemorySensitivity.PERSONAL,actions.defaultSensitivity)
    }

    @Test fun missingOrChangedActualUpdateTargetCannotBeApprovedButMayBeRejected() {
        for(item in listOf(update.copy(targetContent=null),update.copy(targetVersion=null),update.copy(targetMemoryId=null))) {
            val actions=MemoryProposalReviewRules.actions(item,now)
            assertFalse(actions.approve)
            assertTrue(actions.reject)
            assertTrue(actions.sensitivityChoices.isEmpty())
        }
    }

    @Test fun reviewedOrStaleNeverShowsMutationControlsEvenIfLegacyContentExists() {
        for(state in listOf(MemoryProposalState.APPROVED,MemoryProposalState.REJECTED,MemoryProposalState.STALE)) {
            val actions=MemoryProposalReviewRules.actions(create.copy(state=state),now)
            assertFalse(actions.approve)
            assertFalse(actions.reject)
        }
    }

    @Test fun expiredProposalAndErasedEvidenceCannotBeApproved() {
        assertFalse(MemoryProposalReviewRules.actions(create.copy(expiresAt=now),now).approve)
        val missing=MemoryProposalReviewRules.actions(create.copy(sourceQuote="",content=""),now)
        assertFalse(missing.approve)
        assertTrue(missing.reject)
    }

    @Test fun busyOrFailedPageCannotAuthorizeAnActionOrBeMistakenForAnEmptySuccess() {
        val session=MemoryProposalReviewUiSession()
        for(page in listOf(MemoryProposalPage(listOf(create),busy=true),MemoryProposalPage(listOf(create),failed=true))) {
            val ticket=session.beginLoad()
            assertNotNull(ticket)
            assertTrue(session.acceptLoad(ticket!!,page))
            assertEquals(page,session.page)
            assertNull(session.beginReview(create,ProposalReviewAction.APPROVE,MemorySensitivity.SENSITIVE,now))
        }
    }

    @Test fun latePageCannotReplaceNewerVisibleProposalList() {
        val session=MemoryProposalReviewUiSession()
        val earlier=session.beginLoad()!!
        val newer=session.beginLoad()!!
        assertTrue(session.acceptLoad(newer,MemoryProposalPage(listOf(update))))
        assertFalse(session.acceptLoad(earlier,MemoryProposalPage(listOf(create))))
        assertEquals(listOf(update),session.page?.items)
    }

    @Test fun selectedProposalMustEqualCurrentDisplayedImmutableRecord() {
        val session=pageSession(update.copy(targetVersion=4,targetContent="new actual value"))
        assertNull(session.beginReview(update,ProposalReviewAction.APPROVE,MemorySensitivity.PERSONAL,now))
        assertNull(session.beginReview(update,ProposalReviewAction.REJECT,null,now))
    }

    @Test fun actualApproveCannotBeRepeatedAndOnlyRepositoryAppliedAcknowledgesIt() {
        val session=pageSession(create)
        val ticket=session.beginReview(create,ProposalReviewAction.APPROVE,MemorySensitivity.NORMAL,now)
        assertNotNull(ticket)
        assertEquals(create.id,ticket!!.id)
        assertEquals(MemorySensitivity.NORMAL,ticket.sensitivity)
        assertTrue(session.reviewing)
        assertNull(session.beginReview(create,ProposalReviewAction.APPROVE,MemorySensitivity.NORMAL,now))
        assertNull(session.beginLoad())
        assertEquals(MemoryProposalState.PENDING_REVIEW,session.page?.items?.single()?.state)
        assertEquals(MemoryProposalReviewResult.APPLIED,session.completeReview(ticket,MemoryProposalReviewResult.APPLIED))
        assertFalse(session.reviewing)
        assertNull(session.page)
        assertNull(session.completeReview(ticket,MemoryProposalReviewResult.APPLIED))
    }

    @Test fun failedAndStaleActualReviewResultsAreNeverReportedAsAppliedAndMustReload() {
        for(result in listOf(MemoryProposalReviewResult.STALE,MemoryProposalReviewResult.ALREADY_REVIEWED,
            MemoryProposalReviewResult.NOT_FOUND,MemoryProposalReviewResult.BUSY,MemoryProposalReviewResult.DENIED,
            MemoryProposalReviewResult.FAILED)) {
            val session=pageSession(create)
            val ticket=session.beginReview(create,ProposalReviewAction.APPROVE,MemorySensitivity.SENSITIVE,now)
            assertNotNull(ticket)
            assertEquals(result,session.completeReview(ticket!!,result))
            assertNull(session.page)
            assertNotNull(session.beginLoad())
        }
    }

    @Test fun rejectRequiresExactPendingConfirmationAndActualRepositoryAck() {
        val session=pageSession(create)
        val ticket=session.beginReview(create,ProposalReviewAction.REJECT,null,now)
        assertNotNull(ticket)
        assertNull(ticket!!.sensitivity)
        assertEquals(MemoryProposalReviewResult.REJECTED,session.completeReview(ticket,MemoryProposalReviewResult.REJECTED))
    }

    @Test fun updateApproveNeverAllowsSensitivityDowngrade() {
        val session=pageSession(update)
        assertNull(session.beginReview(update,ProposalReviewAction.APPROVE,MemorySensitivity.NORMAL,now))
        assertNotNull(session.beginReview(update,ProposalReviewAction.APPROVE,MemorySensitivity.SENSITIVE,now))
    }

    @Test fun dismissedDialogInvalidatesLateReviewCompletionAndPageReload() {
        val session=pageSession(create)
        val ticket=session.beginReview(create,ProposalReviewAction.REJECT,null,now)
        assertNotNull(ticket)
        session.closed()
        assertNull(session.completeReview(ticket!!,MemoryProposalReviewResult.REJECTED))
        assertNull(session.beginLoad())
        assertNull(session.page)
    }
}
