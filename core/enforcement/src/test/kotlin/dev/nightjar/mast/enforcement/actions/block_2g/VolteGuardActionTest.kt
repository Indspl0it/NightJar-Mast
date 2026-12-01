package dev.nightjar.mast.enforcement.actions.block_2g

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleFeatures
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.actions.root_toggle.TwoGBlocked
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetRig
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.enforcement.runtime.Rig
import kotlinx.coroutines.test.runTest
import org.junit.Test
import javax.inject.Provider

/** The VoLTE change of the voice guard as a journal transaction. */
class VolteGuardActionTest {
    private class Toggles(initial: Map<Int, Boolean>) : RootTogglePort {
        val volte = initial.toMutableMap()
        val writes = mutableListOf<Pair<Int, Boolean>>()
        var refuseWrite = false

        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? =
            if (toggle == RootToggle.IMS_VOLTE && slot != null) volte[slot] else null

        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite {
            if (refuseWrite || toggle != RootToggle.IMS_VOLTE || slot == null) return ToggleWrite.NotWritten("refused")
            writes += slot to enabled
            volte[slot] = enabled
            return ToggleWrite.Done
        }
    }

    private val net = NetRig()
    private val toggles = Toggles(mapOf(0 to false, 1 to true))
    private val twoGBlocked = mutableMapOf<Int, Boolean>()
    private val twoGUnreadable = mutableSetOf<Int>()
    private val action = VolteGuardAction(toggles, RootToggleFeatures.IMS_VOLTE, TwoGBlocked { slot -> if (slot in twoGUnreadable) null else twoGBlocked[slot] ?: false })
    private val switch = JournaledVolteSwitch(action, Provider { net.rig.runtime }) { slot ->
        val record = net.rig.journal.persisted.firstOrNull {
            it.featureId == VolteGuardAction.FEATURE_ID && it.sim == SimSlot(slot) && it.state == JournalState.COMMITTED
        }
        record == null || action.revert(record) is RevertResult.Reverted
    }

    @Test
    fun `turning VoLTE on during a call reports the call and changes nothing`() = runTest {
        val calls = FakeCallContext(CallActivity.CALL)
        val rig = Rig(callContext = calls)
        val duringCall = JournaledVolteSwitch(action, Provider { rig.runtime }) { true }

        assertThat(duringCall.turnOn(0)).isEqualTo(VolteChange.CALL_ACTIVE)
        assertThat(toggles.writes).isEmpty()
        assertThat(rig.journal.persisted).isEmpty()

        calls.set(CallActivity.IDLE)
        assertThat(duringCall.turnOn(0)).isEqualTo(VolteChange.CHANGED)
    }

    @Test
    fun `turning VoLTE on is one journal transaction that holds the old value`() = runTest {
        assertThat(switch.turnOn(0)).isEqualTo(VolteChange.CHANGED)

        assertThat(toggles.volte[0]).isTrue()
        val record = net.rig.journal.persisted.single { it.featureId == VolteGuardAction.FEATURE_ID }
        assertThat(record.mechanism).isEqualTo(VolteGuardAction.MECHANISM)
        assertThat(record.prevValue).isEqualTo(VolteGuardAction.OFF)
        assertThat(record.newValue).isEqualTo(VolteGuardAction.ON)
        assertThat(record.sim).isEqualTo(SimSlot(0))
    }

    @Test
    fun `restore puts VoLTE back to the old value of the journal`() = runTest {
        switch.turnOn(0)

        assertThat(switch.restore(0)).isTrue()

        assertThat(toggles.volte[0]).isFalse()
        assertThat(toggles.writes).containsExactly(0 to true, 0 to false).inOrder()
    }

    @Test
    fun `a value that cannot be read still changes and the journal holds no old value`() = runTest {
        toggles.volte.remove(0)

        assertThat(switch.turnOn(0)).isEqualTo(VolteChange.CHANGED)

        assertThat(toggles.writes).containsExactly(0 to true)
        val record = net.rig.journal.persisted.single { it.featureId == VolteGuardAction.FEATURE_ID }
        assertThat(record.prevValue).isNull()
        assertThat(record.prevAbsent).isFalse()
    }

    @Test
    fun `a switch that the phone refuses leaves no committed change`() = runTest {
        toggles.refuseWrite = true

        assertThat(switch.turnOn(0)).isEqualTo(VolteChange.NOT_WRITTEN)

        assertThat(toggles.volte[0]).isFalse()
        assertThat(net.rig.journal.persisted.none { it.state == JournalState.COMMITTED }).isTrue()
    }

    @Test
    fun `the switch reads the value of each SIM`() = runTest {
        assertThat(switch.read(0)).isFalse()
        assertThat(switch.read(1)).isTrue()
        assertThat(switch.read(2)).isNull()
    }

    @Test
    fun `a restore never puts VoLTE off while 2G is still blocked on the SIM by another feature`() = runTest {
        switch.turnOn(0)
        twoGBlocked[0] = true
        toggles.writes.clear()

        assertThat(switch.restore(0)).isFalse()

        assertThat(toggles.volte[0]).isTrue()
        assertThat(toggles.writes).isEmpty()
        val record = net.rig.journal.persisted.single { it.featureId == VolteGuardAction.FEATURE_ID }
        assertThat(action.revert(record)).isInstanceOf(RevertResult.Refused::class.java)

        // Cell avoid ends: 2G is allowed, so VoLTE goes back.
        twoGBlocked[0] = false
        assertThat(switch.restore(0)).isTrue()
        assertThat(toggles.volte[0]).isFalse()
    }

    @Test
    fun `a restore keeps VoLTE on and says why when the 2G state cannot be read`() = runTest {
        switch.turnOn(0)
        twoGUnreadable += 0
        toggles.writes.clear()

        assertThat(switch.restore(0)).isFalse()

        assertThat(toggles.volte[0]).isTrue()
        assertThat(toggles.writes).isEmpty()
        val record = net.rig.journal.persisted.single { it.featureId == VolteGuardAction.FEATURE_ID }
        val result = action.revert(record)
        assertThat(result).isInstanceOf(RevertResult.Refused::class.java)
        assertThat((result as RevertResult.Refused).detail).isEqualTo(VolteGuardAction.VOLTE_KEPT_2G_UNREADABLE)

        twoGUnreadable.clear()
        assertThat(switch.restore(0)).isTrue()
        assertThat(toggles.volte[0]).isFalse()
    }

    @Test
    fun `a restore on another SIM is not held by the 2G block of this SIM`() = runTest {
        switch.turnOn(0)
        twoGBlocked[1] = true

        assertThat(switch.restore(0)).isTrue()
        assertThat(toggles.volte[0]).isFalse()
    }

    @Test
    fun `a revert of a value that someone else already put back writes nothing`() = runTest {
        switch.turnOn(0)
        val record = net.rig.journal.persisted.single { it.featureId == VolteGuardAction.FEATURE_ID }
        toggles.volte[0] = false
        toggles.writes.clear()

        assertThat(action.revert(record)).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(toggles.writes).isEmpty()
    }
}
