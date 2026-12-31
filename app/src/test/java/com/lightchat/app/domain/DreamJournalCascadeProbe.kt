package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Test-only bridge between real host SQLite source deletion and actual pure
 * journal transitions. No native DB, model, network or worker is invoked.
 */
object DreamJournalCascadeProbe {
    private val consent = DreamJournalConsent(enabled = true, generation = 9)
    private val cap = DreamJournalLimits(2, 100L, 5L)
    private val rows = listOf(
        MessageNode("u1", "c1", null, Role.USER, "Synthetic durable source one"),
        MessageNode("u2", "c1", "u1", Role.USER, "Synthetic durable source two"),
        MessageNode("u3", "c2", null, Role.USER, "Synthetic durable source three"),
    ).map { DreamJournalSource(it, persisted = true, allowed = true, branch = DreamBranchState.ACTIVE) }
    private val staleLookup: Map<Long, DreamSourceLookup> = rows.mapIndexed { i, row ->
        (i + 1L) to DreamSourceLookup.Found(row, 20L)
    }.toMap()

    @JvmStatic fun main(args: Array<String>) {
        when (args.single()) {
            "prepare" -> {
                var state = DreamJournalState()
                for (row in rows) {
                    val next = DreamSourceJournal.admit(state, state.revision, consent,
                        DreamJournalAdmission(row,DreamAdmissionOrigin.DURABLE_COMMIT,9L)) as DreamJournalResult.Changed
                    state = next.state
                }
                val prepared = DreamSourceJournal.prepare(state,state.revision,consent,staleLookup,cap) as DreamJournalResult.Changed
                println(Json.encodeToString(prepared.state))
            }
            "evaluate-cascade" -> {
                // Actual host SQLite caller reconstructed the live event list
                // and immutable active ticket from its real persisted rows.
                val state = Json.decodeFromString<DreamJournalState>(readln())
                val fingerprint = state.activeBatch!!.fingerprint
                val node = rows.first().message
                val context = DreamValidationContext(fingerprint,"c1",9L,9L,
                    mapOf("s1" to DreamSourceSnapshot(node,node,persistedAndAllowed=true)),enabled=true)
                val proposal = DreamProposalValidator.validate(DreamSuggestionBatch(fingerprint,emptyList()),context)
                // Deliberately stale Found lookup: a missing real event row
                // must be enough to reject commit even before live row proof.
                val commit = DreamSourceJournal.commit(state,state.revision,fingerprint,consent,staleLookup,
                    proposal,budget(state,false))
                val discard = DreamSourceJournal.discard(state,state.revision,fingerprint,budget(state,true).ledger)
                val result = buildJsonObject {
                    put("commit", when (commit) {
                        is DreamJournalResult.Rejected -> commit.reason.name
                        is DreamJournalResult.Changed -> commit.event.name
                    })
                    put("discard", when (discard) {
                        is DreamJournalResult.Rejected -> discard.reason.name
                        is DreamJournalResult.Changed -> discard.event.name
                    })
                    if (discard is DreamJournalResult.Changed) {
                        put("cursor", discard.state.cursor)
                        val next = DreamSourceJournal.prepare(discard.state,discard.state.revision,consent,staleLookup,cap)
                        if (next is DreamJournalResult.Changed) {
                            put("next_sequences",JsonArray(next.state.activeBatch!!.events.map { JsonPrimitive(it.sequence) }))
                        }
                    }
                }
                println(result)
            }
            else -> error("unsupported cascade test operation")
        }
    }

    private fun budget(state: DreamJournalState, uncertain: Boolean): DreamBudgetResult.Changed {
        val batch = state.activeBatch!!
        val config = DreamBudgetLimits(1000L,0L,10,DreamPriceSnapshot("JPY",0L,0L))
        val access = DreamBudgetAccess(true,9L,true,true)
        val request = DreamBudgetRequest("a1",batch.fingerprint,10L,9L,batch.estimatedInputTokens,10L)
        val reserved = DreamBudgetReservation.reserve(DreamBudgetLedger(),0L,request,access,config) as DreamBudgetResult.Changed
        val sent = DreamBudgetReservation.grantDispatch(reserved.ledger,reserved.ledger.revision,"a1",10L,access,config) as DreamBudgetResult.Changed
        return (if (uncertain) {
            DreamBudgetReservation.recordUncertain(sent.ledger,sent.ledger.revision,"a1",null,null)
        } else DreamBudgetReservation.settle(sent.ledger,sent.ledger.revision,"a1",access,null,null)) as DreamBudgetResult.Changed
    }
}
