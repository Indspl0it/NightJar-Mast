package dev.nightjar.mast.enforcement.restore

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsMemory
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.SetIdHoldPort
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.SuplAgpsAction
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.Rig
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * A revert of a change whose previous value the action cannot write. The SUPL action reads a
 * partial hold of its own parts as [SuplAgpsAction.PARTIAL], so a change from that state has it as
 * its previous value. A revert releases every part, and the phone then reads
 * [SuplAgpsAction.FREE].
 */
class RevertTargetTest {
    private val rig = Rig()
    private val reverter = JournalReverter(rig.journal, rig.clock, FakeLog())

    private class FakeAgps(var enabled: Boolean = true) : AgpsSettingPort {
        val sets = mutableListOf<Boolean>()

        override suspend fun isEnabled(): Boolean = enabled

        override suspend fun set(enabled: Boolean): ControlResult {
            sets += enabled
            this.enabled = enabled
            return ControlResult.Done(null)
        }
    }

    private class FakeSetId(var withheld: Boolean = false) : SetIdHoldPort {
        val sets = mutableListOf<Boolean>()

        override suspend fun status(): HookModeStatus = HookModeStatus.READY

        override suspend fun withheld(): Boolean = withheld

        override suspend fun setWithheld(withhold: Boolean, txn: TxnId): ControlResult {
            sets += withhold
            withheld = withhold
            return ControlResult.Done(null)
        }
    }

    private val agps = FakeAgps()

    /** A committed change of the second SIM from a partial hold to the strip mode. */
    private suspend fun partialToStrip(): JournalRecord {
        val begun = JournalRecord(
            txnId = TxnId(10),
            featureId = SuplAgpsAction.ID,
            actionId = SuplAgpsAction.ID,
            mechanism = SuplAgpsAction.MECHANISM,
            target = SuplAgpsAction.ID,
            sim = SimSlot(1),
            prevValue = SuplAgpsAction.PARTIAL,
            newValue = SuplAgpsAction.STRIP_IMSI,
            state = JournalState.BEGUN,
            trigger = "policy",
            begunMs = rig.clock.wallMs(),
        )
        assertThat(rig.journal.begin(begun)).isTrue()
        assertThat(
            rig.journal.transition(begun.txnId, JournalState.COMMITTED, rig.clock.wallMs(), SuplAgpsAction.STRIP_IMSI, null),
        ).isTrue()
        return rig.journal.persisted.single()
    }

    @Test
    fun `a revert of a change from a partial hold writes nothing when the action holds nothing`() = runTest {
        val store = InMemoryActionMemoryStore(AgpsMemory())
        val setId = FakeSetId()
        val action = SuplAgpsAction(agps, store, setId = setId)
        val record = partialToStrip()

        val outcome = reverter.revert(record, action, "user")

        assertThat(outcome).isEqualTo(RevertOutcome.AlreadyPrevious)
        // No revert record, so no failed row: the change is closed.
        assertThat(rig.journal.persisted.map { it.state }).containsExactly(JournalState.REVERTED)
        assertThat(setId.sets).isEmpty()
        assertThat(agps.sets).isEmpty()
        assertThat(store.state).isEqualTo(AgpsMemory())
    }

    @Test
    fun `a revert of a change from a partial hold releases the hold and commits at the free value`() = runTest {
        val store = InMemoryActionMemoryStore(AgpsMemory(mode = SuplAgpsAction.MODE_STRIP_IMSI, setIdWithheld = true))
        val setId = FakeSetId(withheld = true)
        val action = SuplAgpsAction(agps, store, setId = setId)
        val record = partialToStrip()

        val outcome = reverter.revert(record, action, "user")

        assertThat(outcome).isInstanceOf(RevertOutcome.Reverted::class.java)
        assertThat(setId.sets).containsExactly(false)
        assertThat(store.state).isEqualTo(AgpsMemory())
        val revert = rig.journal.persisted.single { it.revertOf != null }
        assertThat(revert.state).isEqualTo(JournalState.COMMITTED)
        assertThat(revert.prevValue).isEqualTo(SuplAgpsAction.STRIP_IMSI)
        assertThat(revert.newValue).isEqualTo(SuplAgpsAction.FREE)
        assertThat(revert.readback).isEqualTo(SuplAgpsAction.FREE)
        assertThat(rig.journal.persisted.single { it.txnId == record.txnId }.state).isEqualTo(JournalState.REVERTED)
    }
}
