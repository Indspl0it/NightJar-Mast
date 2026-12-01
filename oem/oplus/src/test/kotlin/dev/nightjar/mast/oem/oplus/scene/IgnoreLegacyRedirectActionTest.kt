package dev.nightjar.mast.oem.oplus.scene

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.oem.oplus.samode.SaModeMemoryStore
import kotlinx.coroutines.test.runTest
import org.junit.Test

class IgnoreLegacyRedirectActionTest {

    /** A modem with a scene state per slot. [ignoreSends] answers success and changes nothing. */
    private class FakePort : OplusScenePort {
        val states: HashMap<Int, Int> = hashMapOf(0 to 0, 1 to 0)
        val sends: MutableList<Triple<Int, Int, TxnId>> = mutableListOf()
        var ignoreSends: Boolean = false
        var answer: SceneSend = SceneSend.TAKEN

        override suspend fun read(slot: Int): Int? = states[slot]

        override suspend fun send(slot: Int, mode: Int, txn: TxnId): SceneSend {
            sends += Triple(slot, mode, txn)
            if (!ignoreSends && answer == SceneSend.TAKEN) states[slot] = mode
            return answer
        }
    }

    private class MemoryStore : SaModeMemoryStore {
        var recorded: Map<Int, Int> = emptyMap()
        var failSaves: Boolean = false
        var unreadable: Boolean = false

        override suspend fun load(): Map<Int, Int>? = if (unreadable) null else recorded

        override suspend fun save(recorded: Map<Int, Int>): Boolean {
            if (failSaves) return false
            this.recorded = recorded
            return true
        }
    }

    private val port = FakePort()
    private val store = MemoryStore()
    private val action = IgnoreLegacyRedirectAction(port, store)
    private val target = Target(IgnoreLegacyRedirectAction.FEATURE_ID, SimSlot.DEVICE)
    private val txn = TxnId(11L)

    private suspend fun planFor(featureValue: String): Plan {
        val value = checkNotNull(IgnoreLegacyRedirectAction.encode(featureValue))
        val outcome = action.plan(DesiredState(target, value, "test"), action.observe(target))
        return (outcome as PlanOutcome.Change).plan
    }

    private fun recordOf(plan: Plan) = JournalRecord(
        txnId = TxnId(7L),
        featureId = action.featureId,
        actionId = action.meta.id,
        mechanism = IgnoreLegacyRedirectAction.MECHANISM,
        target = action.featureId,
        sim = SimSlot.DEVICE,
        prevValue = plan.previousValue,
        newValue = plan.newValue,
        state = JournalState.COMMITTED,
        trigger = "test",
        begunMs = 1L,
        committedMs = 2L,
    )

    @Test
    fun `the encodings back on and off only`() {
        assertThat(IgnoreLegacyRedirectAction.encode("on")).isEqualTo(IgnoreLegacyRedirectAction.ON)
        assertThat(IgnoreLegacyRedirectAction.encode("off")).isEqualTo(IgnoreLegacyRedirectAction.OFF)
        assertThat(IgnoreLegacyRedirectAction.encode("auto")).isNull()
    }

    @Test
    fun `on records each slot first, enters the scene and reads it back`() = runTest {
        val plan = planFor("on")
        assertThat(plan.previousValue).isEqualTo(IgnoreLegacyRedirectAction.OFF)
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)

        val result = action.apply(plan, txn)

        assertThat(result).isEqualTo(ApplyResult.Applied(IgnoreLegacyRedirectAction.ON))
        assertThat(store.recorded).containsExactly(0, 0, 1, 0)
        assertThat(port.sends).containsExactly(Triple(0, 1, txn), Triple(1, 1, txn)).inOrder()
        assertThat(action.observe(target).value).isEqualTo(IgnoreLegacyRedirectAction.ON)
    }

    @Test
    fun `a slot that does not answer is left out`() = runTest {
        port.states.remove(1)

        assertThat(action.apply(planFor("on"), txn)).isEqualTo(ApplyResult.Applied(IgnoreLegacyRedirectAction.ON))

        assertThat(store.recorded.keys).containsExactly(0)
        assertThat(port.sends.map { it.first }).containsExactly(0)
    }

    @Test
    fun `no answering slot leaves the state unknown and the plan unknown`() = runTest {
        port.states.clear()

        val actual = action.observe(target)

        assertThat(actual.known).isFalse()
        assertThat(action.plan(DesiredState(target, IgnoreLegacyRedirectAction.ON, "test"), actual)).isEqualTo(PlanOutcome.Unknown)
    }

    @Test
    fun `a scene the OEM already entered is not recorded as ours, so it reads off until recorded`() = runTest {
        port.states[0] = 1
        port.states[1] = 1

        assertThat(action.observe(target).value).isEqualTo(IgnoreLegacyRedirectAction.OFF)
        assertThat(action.apply(planFor("on"), txn)).isEqualTo(ApplyResult.Applied(IgnoreLegacyRedirectAction.ON))

        // Nothing to send: the scene is on. Off later gives the OEM its scene back.
        assertThat(port.sends).isEmpty()
        assertThat(store.recorded).containsExactly(0, 1, 1, 1)
    }

    @Test
    fun `after the OEM exits the scene at a radio power-on the value is off and on applies again`() = runTest {
        action.apply(planFor("on"), txn)
        port.states[0] = 0

        assertThat(action.observe(target).value).isEqualTo(IgnoreLegacyRedirectAction.OFF)
        val again = planFor("on")
        assertThat(action.apply(again, txn)).isEqualTo(ApplyResult.Applied(IgnoreLegacyRedirectAction.ON))
        assertThat(port.sends.last()).isEqualTo(Triple(0, 1, txn))
    }

    @Test
    fun `off restores each recorded state and clears the memory`() = runTest {
        action.apply(planFor("on"), txn)

        val off = planFor("off")
        assertThat(action.apply(off, txn)).isEqualTo(ApplyResult.Applied(IgnoreLegacyRedirectAction.OFF))

        assertThat(port.states).containsExactly(0, 0, 1, 0)
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `a revert goes back to off`() = runTest {
        val on = planFor("on")
        action.apply(on, txn)

        val result = action.revert(recordOf(on))

        assertThat(result).isEqualTo(RevertResult.Reverted(IgnoreLegacyRedirectAction.OFF))
        assertThat(port.sends.last()).isEqualTo(Triple(1, 0, TxnId(7L)))
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `on runs at once`() = runTest {
        val plan = planFor("on")

        assertThat(action.apply(plan, txn)).isEqualTo(ApplyResult.Applied(IgnoreLegacyRedirectAction.ON))
        assertThat(port.sends).isNotEmpty()
    }

    @Test
    fun `a success answer that changes nothing fails the read-back`() = runTest {
        port.ignoreSends = true

        val result = action.apply(planFor("on"), txn)

        assertThat(result).isInstanceOf(ApplyResult.Failed::class.java)
    }

    @Test
    fun `an uncertain send is uncertain`() = runTest {
        port.answer = SceneSend.UNCERTAIN

        assertThat(action.apply(planFor("on"), txn)).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    @Test
    fun `without a stored record nothing is sent`() = runTest {
        store.failSaves = true

        val result = action.apply(planFor("on"), txn)

        assertThat(result).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(port.sends).isEmpty()
    }

    @Test
    fun `an unreadable memory refuses the change`() = runTest {
        val plan = planFor("on")
        store.unreadable = true

        assertThat(action.preflight(plan)).isInstanceOf(PreflightResult.Refused::class.java)
        assertThat(action.apply(plan, txn)).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(port.sends).isEmpty()
    }

    @Test
    fun `a per-SIM target is not served`() = runTest {
        val perSim = Target(IgnoreLegacyRedirectAction.FEATURE_ID, SimSlot(0))

        assertThat(action.observe(perSim).known).isFalse()
    }

    @Test
    fun `off with a leftover record clears it`() = runTest {
        action.apply(planFor("on"), txn)
        // The OEM exited the scene on both slots: the value is off, but the records stay.
        port.states[0] = 0
        port.states[1] = 0

        val plan = planFor("off")
        assertThat(action.apply(plan, txn)).isEqualTo(ApplyResult.Applied(IgnoreLegacyRedirectAction.OFF))
        assertThat(store.recorded).isEmpty()
    }
}
