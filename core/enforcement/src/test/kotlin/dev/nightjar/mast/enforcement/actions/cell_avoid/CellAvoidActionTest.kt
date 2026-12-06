package dev.nightjar.mast.enforcement.actions.cell_avoid

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuard
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuardReason
import dev.nightjar.mast.enforcement.actions.block_2g.VolteChange
import dev.nightjar.mast.enforcement.actions.block_2g.VolteHeldOff
import dev.nightjar.mast.enforcement.actions.block_2g.VolteSwitch
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.ReactiveTrigger
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.enforcement.mechanisms.nettype.FakeMaskPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.Masks
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetRig
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.nettype.VoiceCheck
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class CellAvoidActionTest {
    private val id = CellAvoidFeatures.AVOID_SUSPECT_CELL_ID
    private val sim = SimSlot(0)
    private val target = Target(id, sim)
    private val on = CellAvoidAction.ON
    private val off = CellAvoidAction.OFF

    // Synthetic cells of the test network 001-01.
    private val gsmCell = "gsm:001-01:1:256"
    private val umtsCell = "umts:001-01:1:300"
    private val lteCell = "lte:001-01:1:4096"

    private class Triggers : ReactiveTriggerSource {
        var trigger: ReactiveTrigger? = null

        override fun active(featureId: String, sim: SimSlot): ReactiveTrigger? = trigger
    }

    private class FakeBars : CellBarPort {
        val located = mutableMapOf<String, BarCell>()
        val bars = mutableListOf<BarCell>()
        val unbars = mutableListOf<BarCell>()
        var barResult: BarResult = BarResult.Done

        override suspend fun locate(cellKey: String): BarCell? = located[cellKey]

        override suspend fun bar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult {
            bars += cell
            return barResult
        }

        override suspend fun unbar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult {
            unbars += cell
            return BarResult.Done
        }
    }

    private val net = NetRig()
    private val triggers = Triggers()
    private val bars = FakeBars()
    private val store = InMemoryActionMemoryStore(CellAvoidMemory())

    private fun action(withBars: Boolean = true) = CellAvoidAction(
        featureId = id,
        controller = net.controller,
        bars = if (withBars) bars else null,
        triggers = triggers,
        memory = store,
        restarts = { restartCount },
    )

    private var restartCount = 0L

    /** The user marked [cell] as untrusted. A mark has no end time: it ends when the user removes it. */
    private fun reaction(cell: String, id: String = "untrusted:1") {
        triggers.trigger = ReactiveTrigger(id, cell)
    }

    private fun plan(from: String, to: String) = Plan(target, from, false, to, CellAvoidAction.MECHANISM)

    private fun record(prev: String, new: String) = JournalRecord(
        txnId = TxnId(1),
        featureId = id,
        actionId = id,
        mechanism = CellAvoidAction.MECHANISM,
        target = "avoid_suspect_cell/0",
        sim = sim,
        prevValue = prev,
        newValue = new,
        state = JournalState.COMMITTED,
        committedMs = 2_000L,
        trigger = "reaction",
        begunMs = 1_000,
    )

    @Test
    fun `only on and off are encoded`() {
        assertThat(CellAvoidAction.encode("on")).isEqualTo(on)
        assertThat(CellAvoidAction.encode("off")).isEqualTo(off)
        assertThat(CellAvoidAction.encode("auto:worth_a_look")).isNull()
    }

    @Test
    fun `a 2G cell is avoided by blocking 2G on its SIM`() = runTest {
        reaction(gsmCell)
        val action = action()

        val change = (action.plan(DesiredState(target, on, "reaction"), action.observe(target)) as PlanOutcome.Change).plan
        assertThat(change.risky).isTrue()
        assertThat(action.preflight(change)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(action.verify(change)).isInstanceOf(VerifyResult.Verified::class.java)
        assertThat(net.mask(0)).isEqualTo(Masks.NO_2G)
        assertThat(net.mask(1)).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `the end of the trigger removes the block without waiting`() = runTest {
        reaction(gsmCell)
        val action = action()
        action.apply(plan(off, on), TxnId(1))
        triggers.trigger = null

        assertThat(action.observe(target).value).isEqualTo(on)
        val removal = (action.plan(DesiredState(target, off, "policy"), action.observe(target)) as PlanOutcome.Change).plan
        assertThat(action.apply(removal, TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(net.mask(0)).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `a block of the app is applied like a mark of the user, saved and read back`() = runTest {
        // The app names the cell with its own trigger id. The action does not tell the two apart.
        reaction(gsmCell, id = "auto_block:$gsmCell")
        val action = action()

        val change = (action.plan(DesiredState(target, on, "reaction"), action.observe(target)) as PlanOutcome.Change).plan
        assertThat(action.preflight(change)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(on))

        // The avoidance is saved in the memory with the trigger of the app, and the state reads back as on.
        val saved = store.load()?.of("$id@${sim.index}")
        assertThat(saved?.trigger).isEqualTo("auto_block:$gsmCell")
        assertThat(saved?.cellKey).isEqualTo(gsmCell)
        assertThat(action.observe(target).value).isEqualTo(on)
        assertThat(net.mask(0)).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `a lift of an app block puts the network types back at once`() = runTest {
        reaction(gsmCell, id = "auto_block:$gsmCell")
        val action = action()
        action.apply(plan(off, on), TxnId(1))

        // The coordinator lifts the block: the trigger ends and the feature goes to off.
        triggers.trigger = null
        val removal = (action.plan(DesiredState(target, off, "policy"), action.observe(target)) as PlanOutcome.Change).plan

        assertThat(action.apply(removal, TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(action.observe(target).value).isEqualTo(off)
        assertThat(net.mask(0)).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `after an app kill the memory of an app block still lets the next run remove it`() = runTest {
        reaction(gsmCell, id = "auto_block:$gsmCell")
        action().apply(plan(off, on), TxnId(1))

        // A new action object with the same memory: the process died and started again.
        triggers.trigger = null
        val next = action()

        assertThat(next.observe(target).value).isEqualTo(on)
        val removal = (next.plan(DesiredState(target, off, "policy"), next.observe(target)) as PlanOutcome.Change).plan
        assertThat(next.apply(removal, TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(net.mask(0)).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `a new avoidance applies at once`() = runTest {
        reaction(umtsCell)
        val action = action()

        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(net.mask(0)).isEqualTo(Masks.NO_3G)
    }

    @Test
    fun `a trigger on another cell ends the earlier avoidance first`() = runTest {
        reaction(gsmCell)
        val action = action()
        action.apply(plan(off, on), TxnId(1))
        reaction(umtsCell, id = "untrusted:2")

        assertThat(action.observe(target).value).isEqualTo(off)
        assertThat(action.apply(plan(off, on), TxnId(2))).isEqualTo(ApplyResult.Applied(on))
        assertThat(net.mask(0)).isEqualTo(Masks.NO_3G)
    }

    @Test
    fun `an LTE cell stays barred while the mark stays`() = runTest {
        reaction(lteCell)
        bars.located[lteCell] = BarCell("lte", 1300, 21)
        val action = action()

        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(bars.bars).containsExactly(BarCell("lte", 1300, 21))
        assertThat(net.port.writes).isEmpty()

        // The action has no clock, so no time ends the bar: it still counts as held.
        assertThat(action.observe(target).value).isEqualTo(on)
    }

    @Test
    fun `a modem restart loses the cell bar and the reconciler bars the cell again`() = runTest {
        reaction(lteCell)
        bars.located[lteCell] = BarCell("lte", 1300, 21)
        val action = action()
        action.apply(plan(off, on), TxnId(1))
        assertThat(action.observe(target).value).isEqualTo(on)

        restartCount++

        // The bar is not in force, the mark stays: the next pass plans the avoidance again.
        val lost = action.observe(target)
        assertThat(lost.value).isEqualTo(off)
        val change = action.plan(DesiredState(target, on, "reaction"), lost) as PlanOutcome.Change
        assertThat(action.apply(change.plan, TxnId(2))).isEqualTo(ApplyResult.Applied(on))
        assertThat(bars.bars).hasSize(2)
        assertThat(action.observe(target).value).isEqualTo(on)
    }

    @Test
    fun `a failed bar after a modem restart is reported as failed and not tried again`() = runTest {
        reaction(lteCell)
        bars.located[lteCell] = BarCell("lte", 1300, 21)
        val action = action()
        action.apply(plan(off, on), TxnId(1))
        restartCount++
        bars.barResult = BarResult.Failed("modem_busy")

        val result = action.apply(plan(off, on), TxnId(2))

        assertThat(result).isEqualTo(ApplyResult.Failed("modem_busy"))
        assertThat(bars.bars).hasSize(2)
    }

    @Test
    fun `an LTE cell is unbarred when the mark is removed`() = runTest {
        reaction(lteCell)
        bars.located[lteCell] = BarCell("lte", 1300, 21)
        val action = action()
        action.apply(plan(off, on), TxnId(1))

        triggers.trigger = null
        assertThat(action.apply(plan(on, off), TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(bars.unbars).containsExactly(BarCell("lte", 1300, 21))
    }

    @Test
    fun `an LTE cell cannot be avoided without the cell bar`() = runTest {
        reaction(lteCell)
        val action = action(withBars = false)

        val result = action.preflight(plan(off, on))

        assertThat(result).isEqualTo(PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, CellAvoidAction.CANNOT_AVOID))
    }

    @Test
    fun `a refused bar keeps no memory`() = runTest {
        reaction(lteCell)
        bars.located[lteCell] = BarCell("lte", 1300, 21)
        bars.barResult = BarResult.Refused("capability_unavailable")
        val action = action()

        assertThat(action.apply(plan(off, on), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(store.state?.active).isEmpty()
    }

    @Test
    fun `on without a mark that names a cell plans nothing`() = runTest {
        val action = action()

        assertThat(action.plan(DesiredState(target, on, "user"), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `the revert of an avoidance unbars the cell and never waits`() = runTest {
        reaction(lteCell)
        bars.located[lteCell] = BarCell("nr", 630_000, 500)
        val action = action()
        action.apply(plan(off, on), TxnId(1))

        val result = action.revert(record(off, on))

        assertThat(result).isEqualTo(RevertResult.Reverted(off))
        assertThat(bars.unbars).containsExactly(BarCell("nr", 630_000, 500))
    }

    @Test
    fun `the revert of a removal is refused`() = runTest {
        val result = action().revert(record(on, off))

        assertThat(result).isInstanceOf(RevertResult.Refused::class.java)
    }

    @Test
    fun `a memory that cannot be read counts as empty and the avoidance applies`() = runTest {
        reaction(gsmCell)
        store.state = null
        val action = action()

        assertThat(action.preflight(plan(off, on))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(net.mask(0)).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `a memory that cannot be written still applies and says the old value was not saved`() = runTest {
        reaction(gsmCell)
        store.writable = false
        val action = action()

        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on, oldValueNotSaved = true))
        assertThat(net.mask(0)).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `one failed old-value read still avoids the cell and says the old value was not saved`() = runTest {
        reaction(gsmCell)
        net.port.failNextReads = 1
        val unknown = Plan(target, null, false, on, CellAvoidAction.MECHANISM, risky = true, previousUnknown = true)

        assertThat(action().apply(unknown, TxnId(1))).isEqualTo(ApplyResult.Applied(on, oldValueNotSaved = true))
        assertThat(net.mask(0)).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `an avoidance that cannot be read does not stop a new one and the old value is not saved`() = runTest {
        reaction(umtsCell)
        val action = action()
        action.apply(plan(off, on), TxnId(1))
        reaction(gsmCell, id = "incident:2")
        // The read of the held 3G avoidance fails once; the change goes on.
        net.port.failNextReads = 1

        assertThat(action.apply(plan(off, on), TxnId(2))).isEqualTo(ApplyResult.Applied(on, oldValueNotSaved = true))
        assertThat(net.mask(0)).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `an untrusted 2G cell with VoLTE held off and no 3G keeps 2G for voice and says so`() = runTest {
        // The user's own setting holds VoLTE off, IMS voice is not registered, and the carrier
        // mask has no 3G. Without 2G the SIM could not make calls.
        val volte = object : VolteSwitch {
            val turnedOn = mutableListOf<Int>()
            override suspend fun read(slot: Int): Boolean = false
            override suspend fun turnOn(slot: Int): VolteChange {
                turnedOn += slot
                return VolteChange.CHANGED
            }
            override suspend fun restore(slot: Int): Boolean = true
        }
        val guard = VoiceGuard(volte, onReady = {}, heldOff = VolteHeldOff { true })
        guard.onImsEvent(0, isRegistered = false)
        val rig = NetRig(port = FakeMaskPort(0 to Masks.NO_3G, 1 to Masks.BASELINE))
        val controller = NetworkTypeController(rig.port, rig.store, rig.log, 4.seconds, 5.seconds) {
            VoiceCheck { slot -> guard.check(slot) }
        }
        reaction(gsmCell)
        val action = CellAvoidAction(id, controller, bars, triggers, store, restarts = { restartCount })

        val result = action.apply(plan(off, on), TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat((result as ApplyResult.Refused).detail).isEqualTo("volte_off_by_user")
        assertThat(rig.mask(0)).isEqualTo(Masks.NO_3G)
        assertThat(guard.reasons.value[0]).isEqualTo(VoiceGuardReason.VOLTE_OFF_BY_USER)
        // The guard does not fight the user's VoLTE setting.
        assertThat(volte.turnedOn).isEmpty()
        assertThat(store.state?.of("$id@0")).isNull()
    }

    @Test
    fun `a revert with a memory that cannot be read has nothing to revert`() = runTest {
        reaction(gsmCell)
        val action = action()
        action.apply(plan(off, on), TxnId(1))
        store.state = null

        assertThat(action.revert(record(off, on))).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }
}
