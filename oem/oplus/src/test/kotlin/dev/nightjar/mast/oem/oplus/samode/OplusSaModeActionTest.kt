package dev.nightjar.mast.oem.oplus.samode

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
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OplusSaModeActionTest {

    /** A modem with a 5G mode per slot. [fakeTrue] answers true and changes nothing. */
    private class FakePort : OplusSaModePort {
        val modes: HashMap<Int, Int> = hashMapOf(0 to 3, 1 to 3)
        val writes: MutableList<Pair<Int, Int>> = mutableListOf()
        var fakeTrue: Boolean = false

        override suspend fun read(slot: Int): Int? = modes[slot]

        override suspend fun write(slot: Int, mode: Int): Boolean {
            writes += slot to mode
            if (!fakeTrue) modes[slot] = mode
            return true
        }
    }

    private class MemoryStore : SaModeMemoryStore {
        var recorded: Map<Int, Int> = emptyMap()
        var failSaves: Boolean = false

        override suspend fun load(): Map<Int, Int> = recorded

        override suspend fun save(recorded: Map<Int, Int>): Boolean {
            if (failSaves) return false
            this.recorded = recorded
            return true
        }
    }

    private val port = FakePort()
    private val store = MemoryStore()

    /** The profile enforces NSA only (mode 1) in these tests, so a change is visible. */
    private val config = OplusSaModeConfig("oplus_telephony_ext", 49, 50, 1001, 1, 4)
    private var source = OplusSaModeConfigSource { config }
    private val action = OplusSaModeAction(port, { source.config() }, store)

    private val sim0 = SimSlot(0)
    private val target = Target(OplusSaModeAction.FEATURE_ID, sim0)

    private suspend fun planFor(featureValue: String): Plan {
        val value = checkNotNull(OplusSaModeAction.encode(featureValue))
        val outcome = action.plan(DesiredState(target, value, "test"), action.observe(target))
        return (outcome as PlanOutcome.Change).plan
    }

    private fun recordOf(plan: Plan) = JournalRecord(
        txnId = TxnId(7L),
        featureId = action.featureId,
        actionId = action.meta.id,
        mechanism = OplusSaModeAction.MECHANISM,
        target = action.featureId,
        sim = sim0,
        prevValue = plan.previousValue,
        newValue = plan.newValue,
        state = JournalState.COMMITTED,
        trigger = "test",
        begunMs = 1L,
        committedMs = 2L,
    )

    @Test
    fun `the encodings back on, on where available and off only`() {
        assertThat(OplusSaModeAction.encode("on")).isEqualTo(OplusSaModeAction.ON)
        assertThat(OplusSaModeAction.encode("on_where_available")).isEqualTo(OplusSaModeAction.ON)
        assertThat(OplusSaModeAction.encode("off")).isEqualTo(OplusSaModeAction.OFF)
        assertThat(OplusSaModeAction.encode("suggest")).isNull()
    }

    @Test
    fun `on records the mode, sets the profile mode and reads it back`() = runTest {
        val plan = planFor("on")
        assertThat(plan.previousValue).isEqualTo(OplusSaModeAction.OFF)
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)

        val result = action.apply(plan, TxnId(1L))

        assertThat(result).isEqualTo(ApplyResult.Applied(OplusSaModeAction.ON))
        assertThat(port.modes[0]).isEqualTo(1)
        assertThat(port.modes[1]).isEqualTo(3)
        assertThat(store.recorded).isEqualTo(mapOf(0 to 3))
        assertThat(action.observe(target).value).isEqualTo(OplusSaModeAction.ON)
    }

    @Test
    fun `the stock mode is kept outside the app before the modem changes`() = runTest {
        val kept = mutableListOf<Triple<Int, Int, Int?>>()
        val withPriors = OplusSaModeAction(
            port,
            { source.config() },
            store,
            OplusPriorRecorder { slot, mode ->
                kept += Triple(slot, mode, port.modes[slot])
                true
            },
        )
        val outcome = withPriors.plan(DesiredState(target, OplusSaModeAction.ON, "test"), withPriors.observe(target))

        withPriors.apply((outcome as PlanOutcome.Change).plan, TxnId(1L))

        // Slot 0 had mode 3, and the modem still had it when the record was made.
        assertThat(kept).containsExactly(Triple(0, 3, 3))
        assertThat(port.modes[0]).isEqualTo(1)
    }

    @Test
    fun `a mode that cannot be kept outside the app is still changed`() = runTest {
        val withPriors = OplusSaModeAction(port, { source.config() }, store, OplusPriorRecorder { _, _ -> false })
        val outcome = withPriors.plan(DesiredState(target, OplusSaModeAction.ON, "test"), withPriors.observe(target))

        val result = withPriors.apply((outcome as PlanOutcome.Change).plan, TxnId(1L))

        assertThat(result).isEqualTo(ApplyResult.Applied(OplusSaModeAction.ON))
        assertThat(port.modes[0]).isEqualTo(1)
        assertThat(store.recorded).isEqualTo(mapOf(0 to 3))
    }

    @Test
    fun `a put-back needs no record and a refusing recorder never stops it`() = runTest {
        val on = planFor("on")
        action.apply(on, TxnId(1L))
        val refusing = OplusSaModeAction(port, { source.config() }, store, OplusPriorRecorder { _, _ -> false })

        val result = refusing.revert(recordOf(on))

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(port.modes[0]).isEqualTo(3)
    }

    @Test
    fun `off and the one-tap revert set the recorded mode again`() = runTest {
        val on = planFor("on")
        action.apply(on, TxnId(1L))

        val reverted = action.revert(recordOf(on))

        assertThat(reverted).isEqualTo(RevertResult.Reverted(OplusSaModeAction.OFF))
        assertThat(port.modes[0]).isEqualTo(3)
        assertThat(store.recorded).isEmpty()

        action.apply(planFor("on"), TxnId(2L))
        assertThat(action.apply(planFor("off"), TxnId(3L))).isEqualTo(ApplyResult.Applied(OplusSaModeAction.OFF))
        assertThat(port.modes[0]).isEqualTo(3)
    }

    @Test
    fun `a true answer that changes nothing is a failure and leaves no record`() = runTest {
        port.fakeTrue = true

        val result = action.apply(planFor("on"), TxnId(1L))

        assertThat(result).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(port.modes[0]).isEqualTo(3)
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `a modem restart that puts back the user mode shows off, and on applies it again`() = runTest {
        action.apply(planFor("on"), TxnId(1L))
        port.modes[0] = 3

        assertThat(action.observe(target).value).isEqualTo(OplusSaModeAction.OFF)
        val again = planFor("on")
        assertThat(action.apply(again, TxnId(2L))).isEqualTo(ApplyResult.Applied(OplusSaModeAction.ON))
        // The first recorded mode stays: the revert goes back to the user mode, not to a NightJar mode.
        assertThat(store.recorded).isEqualTo(mapOf(0 to 3))
    }

    @Test
    fun `off with a record left after a modem restart clears the record`() = runTest {
        action.apply(planFor("on"), TxnId(1L))
        port.modes[0] = 3

        val outcome = action.plan(DesiredState(target, OplusSaModeAction.OFF, "test"), action.observe(target))
        val plan = (outcome as PlanOutcome.Change).plan
        assertThat(action.apply(plan, TxnId(2L))).isEqualTo(ApplyResult.Applied(OplusSaModeAction.OFF))
        assertThat(store.recorded).isEmpty()
        assertThat(port.writes).containsExactly(0 to 1)
    }

    @Test
    fun `a memory that cannot be stored stops the change before the modem changes`() = runTest {
        store.failSaves = true

        val result = action.apply(planFor("on"), TxnId(1L))

        assertThat(result).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(port.writes).isEmpty()
    }

    @Test
    fun `on and off both run at once`() = runTest {
        assertThat(action.apply(planFor("on"), TxnId(1L))).isEqualTo(ApplyResult.Applied(OplusSaModeAction.ON))

        assertThat(action.apply(planFor("off"), TxnId(2L))).isEqualTo(ApplyResult.Applied(OplusSaModeAction.OFF))
    }

    @Test
    fun `without profile data the action is unknown and refuses`() = runTest {
        source = OplusSaModeConfigSource { null }

        assertThat(action.observe(target).known).isFalse()
    }

    @Test
    fun `a device target is not supported`() = runTest {
        assertThat(action.observe(Target(OplusSaModeAction.FEATURE_ID, SimSlot.DEVICE)).known).isFalse()
    }
}
