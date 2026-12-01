package dev.nightjar.mast.enforcement.journal

import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.Values

/** A journal whose reads of the open records fail while [failReads] is true. */
internal class FlakyJournal(private val inner: FakeJournalStore) : JournalStore by inner {
    var failReads: Boolean = false
    var reads: Int = 0

    override suspend fun unresolved(): List<JournalRecord> {
        reads += 1
        if (failReads) error("disk read failed")
        return inner.unresolved()
    }
}

/** Short pauses, so that the retry tests run fast in virtual time. */
internal val TEST_CONFIG: ResolverConfig = ResolverConfig(maxPerPass = 16)

/** An open (`begun`) record of [action] for SIM [sim], from the previous to the new value. */
internal fun openRecord(
    action: FakeAction,
    txn: Long,
    sim: Int = 0,
    begunMs: Long = 1_000L,
): JournalRecord = JournalRecord(
    txnId = TxnId(txn),
    featureId = action.featureId,
    actionId = action.meta.id,
    mechanism = FakeAction.MECHANISM,
    target = "${action.featureId}/sim$sim",
    sim = SimSlot(sim),
    prevValue = Values.PREV,
    newValue = Values.NEW,
    state = JournalState.BEGUN,
    trigger = "policy",
    begunMs = begunMs,
)
