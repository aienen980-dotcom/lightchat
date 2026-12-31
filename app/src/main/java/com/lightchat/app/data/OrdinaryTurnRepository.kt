package com.lightchat.app.data

import com.lightchat.app.model.MessageNode

/**
 * The explicit ordinary-turn writer. Generic persistence remains available
 * for the existing storage/import paths, but must not append dream sources.
 */
interface OrdinaryTurnRepository : ConversationRepository {
    /**
     * Save the whole ordinary turn in one SQLite transaction. Only a
     * newly committed result authorizes automatic first dispatch.
     */
    suspend fun commitOrdinaryTurn(plan: OrdinaryTurnPlan): OrdinaryTurnCommitResult

    /** Read an uncertain previous attempt; never write or authorize a fresh request. */
    suspend fun resolveOrdinaryTurn(plan: OrdinaryTurnPlan): OrdinaryTurnCommitResult

    /** Update only the exact existing assistant's terminal state and timestamp, not its active branch. */
    suspend fun finishOrdinaryTurn(message: MessageNode, onlyPending: Boolean = false): Boolean

    /** True when any actual stored attachment row still owns this app-private file. */
    suspend fun hasAttachmentReference(localPath: String): Boolean
}
