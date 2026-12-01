package dev.nightjar.mast.enforcement.restore

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.ApplyMode
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** A change that wrote something and then ended failed is put back by Restore everything, once. */
class FailedChangeRestoreTest {
    private val rig = Rig()
    private val device = FakeDevice()
    private val action = FakeAction(device).apply { applyMode = ApplyMode.WRITE_OTHER }

    private fun restore() = RestoreEverything(
        journal = rig.journal,
        actions = setOf(action),
        pause = null,
        log = rig.log,
        reverter = JournalReverter(rig.journal, rig.clock, rig.log),
    )

    private suspend fun failedChange(): JournalRecord {
        val outcome = rig.runtime.execute(action.request())
        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        val record = rig.only()
        assertThat(record.state).isEqualTo(JournalState.FAILED)
        assertThat(record.readback).isEqualTo(Values.OTHER)
        assertThat(device.value).isEqualTo(Values.OTHER)
        return record
    }

    @Test
    fun `Restore everything puts back what a failed change wrote and a second run does nothing`() = runTest {
        failedChange()
        val restore = restore()

        val first = restore.restore()

        assertThat(first.items).hasSize(1)
        assertThat(first.items.all { it.status.succeeded }).isTrue()
        assertThat(device.value).isEqualTo(Values.PREV)
        assertThat(action.reverted).hasSize(1)
        assertThat(rig.journal.persisted.single { it.revertOf == null }.state).isEqualTo(JournalState.REVERTED)

        val second = restore.restore()

        assertThat(second.items).isEmpty()
        assertThat(action.reverted).hasSize(1)
        assertThat(device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `a failed change that a later change of the setting replaced is closed and never reverted again`() = runTest {
        failedChange()
        // The user changes the setting by hand after the failure.
        device.set("03")
        val restore = restore()

        restore.restore()

        assertThat(device.value).isEqualTo("03")
        assertThat(rig.journal.persisted.single { it.revertOf == null }.state).isEqualTo(JournalState.REVERTED)

        val again = restore.restore()

        assertThat(again.items).isEmpty()
        assertThat(device.value).isEqualTo("03")
    }

    @Test
    fun `a failed change that wrote nothing or has no old value is not open`() {
        val base = JournalRecord(
            txnId = TxnId(1),
            featureId = "f",
            actionId = "a",
            mechanism = "m",
            target = "f/sim0",
            sim = SimSlot(0),
            prevValue = "01",
            newValue = "02",
            readback = "01",
            state = JournalState.FAILED,
            trigger = "t",
            abortReason = "x",
            begunMs = 5L,
        )

        assertThat(OpenChain.effective(base)).isNull()
        assertThat(OpenChain.effective(base.copy(readback = null))).isNull()
        assertThat(OpenChain.effective(base.copy(prevValue = null, readback = "ff"))).isNull()
        assertThat(OpenChain.effective(base.copy(revertOf = TxnId(9), readback = "ff"))).isNull()
        val open = OpenChain.effective(base.copy(readback = "ff"))
        assertThat(open?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(open?.newValue).isEqualTo("ff")
    }
}
