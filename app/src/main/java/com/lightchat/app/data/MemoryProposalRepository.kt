package com.lightchat.app.data

import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.ui.chat.RunIdentity

/** A model can enqueue a review item, not call approve, reject or memory.save.
 * The UI uses explicit human actions for the latter two methods. */
internal interface MemoryProposalRepository {
    suspend fun enqueue(
        identity: RunIdentity,
        session: MemoryToolSession,
        ownerPermit: DispatchPermit,
        source: MemoryProposalSource,
        request: MemoryProposalRequest,
        updateTarget: MemoryToolTarget? = null,
    ): MemoryProposalToolResult

    suspend fun page(after: MemoryProposalCursor? = null, size: Int = 50): MemoryProposalPage

    suspend fun approve(id: String, sensitivity: MemorySensitivity = MemorySensitivity.SENSITIVE): MemoryProposalReviewResult
    suspend fun reject(id: String): MemoryProposalReviewResult
}
