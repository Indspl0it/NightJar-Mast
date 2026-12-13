package dev.nightjar.mast.enforcement.actions.supl_xtra_control

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleOverlayPort
import dev.nightjar.mast.enforcement.mechanisms.module.OverlayReply
import kotlinx.coroutines.test.runTest
import org.junit.Test

class SuplAgpsActionTest {
    private val target = Target(SuplAgpsAction.ID, SimSlot.DEVICE)
    private val held = SuplAgpsAction.HELD_OFF
    private val free = SuplAgpsAction.FREE

    private class FakeAgps(var enabled: Boolean = true) : AgpsSettingPort {
        val sets = mutableListOf<Boolean>()
        var result: ControlResult = ControlResult.Done(null)

        override suspend fun isEnabled(): Boolean = enabled

        override suspend fun set(enabled: Boolean): ControlResult {
            sets += enabled
            if (result is ControlResult.Done) this.enabled = enabled
            return result
        }
    }

    private val agps = FakeAgps()
    private val store = InMemoryActionMemoryStore(AgpsMemory())
    private val action = SuplAgpsAction(agps, store)

    private fun plan(from: String, to: String) = Plan(target, from, false, to, SuplAgpsAction.MECHANISM)

    private fun record(prev: String, new: String) = JournalRecord(
        txnId = TxnId(1),
        featureId = SuplAgpsAction.ID,
        actionId = SuplAgpsAction.ID,
        mechanism = SuplAgpsAction.MECHANISM,
        target = "supl_xtra_control",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        newValue = new,
        state = JournalState.COMMITTED,
        committedMs = 2_000L,
        trigger = "user",
        begunMs = 1_000,
    )

    @Test
    fun `mode off, mode strip_imsi and off are encoded`() {
        assertThat(SuplAgpsAction.encode("mode:off")).isEqualTo(held)
        assertThat(SuplAgpsAction.encode("off")).isEqualTo(free)
        assertThat(SuplAgpsAction.encode("mode:strip_imsi")).isEqualTo(SuplAgpsAction.STRIP_IMSI)
        assertThat(SuplAgpsAction.encode("mode:other")).isNull()
    }

    @Test
    fun `the shield value on is the strip mode`() {
        assertThat(SuplAgpsAction.encode("on")).isEqualTo(SuplAgpsAction.STRIP_IMSI)
    }

    @Test
    fun `a revert to a partial hold or an unknown value puts back the free state`() {
        assertThat(action.revertTarget(SuplAgpsAction.PARTIAL)).isEqualTo(free)
        assertThat(action.revertTarget("7f")).isEqualTo(free)
        assertThat(action.revertTarget(free)).isEqualTo(free)
        assertThat(action.revertTarget(held)).isEqualTo(held)
        assertThat(action.revertTarget(SuplAgpsAction.STRIP_IMSI)).isEqualTo(SuplAgpsAction.STRIP_IMSI)
    }

    private class FakeLock(var lock: Int? = 1, var dataSlot: Int? = 0) : GnssLockPort {
        val sets = mutableListOf<Pair<Int, Int>>()
        var result: ControlResult = ControlResult.Done(null)

        override suspend fun dataSlot(): Int? = dataSlot

        override suspend fun lock(slot: Int): Int? = lock

        override suspend fun setLock(slot: Int, value: Int): ControlResult {
            sets += slot to value
            if (result is ControlResult.Done) lock = value
            return result
        }
    }

    private class FakeSetId(var status: HookModeStatus = HookModeStatus.READY) : SetIdHoldPort {
        var withheld = false
        val sets = mutableListOf<Boolean>()

        override suspend fun status(): HookModeStatus = status

        override suspend fun withheld(): Boolean = withheld

        override suspend fun setWithheld(withhold: Boolean, txn: TxnId): ControlResult {
            sets += withhold
            withheld = withhold
            return ControlResult.Done(null)
        }
    }

    private val lock = FakeLock()
    private val setId = FakeSetId()
    private val full = SuplAgpsAction(agps, store, niLock = lock, setId = setId)
    private val strip = SuplAgpsAction.STRIP_IMSI

    @Test
    fun `mode off also locks network-initiated SUPL and holds the SET ID, and off puts both back`() = runTest {
        assertThat(full.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held))
        assertThat(lock.lock).isEqualTo(3)
        assertThat(setId.withheld).isTrue()
        assertThat(store.state?.niLockStock).isEqualTo(1)

        assertThat(full.apply(plan(held, free), TxnId(2))).isEqualTo(ApplyResult.Applied(free))
        assertThat(lock.lock).isEqualTo(1)
        assertThat(setId.withheld).isFalse()
        assertThat(agps.enabled).isTrue()
        assertThat(store.state).isEqualTo(AgpsMemory())
    }

    @Test
    fun `a lock that has the network-initiated bit already is stored but not set`() = runTest {
        lock.lock = 2

        full.apply(plan(free, held), TxnId(1))
        full.apply(plan(held, free), TxnId(2))

        assertThat(lock.sets).isEmpty()
        assertThat(lock.lock).isEqualTo(2)
    }

    @Test
    fun `without a data SIM or without a lock in the configuration the other parts hold`() = runTest {
        lock.dataSlot = null
        assertThat(full.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held))
        full.apply(plan(held, free), TxnId(2))

        lock.dataSlot = 0
        lock.lock = GnssLockPort.ABSENT
        assertThat(full.apply(plan(free, held), TxnId(3))).isEqualTo(ApplyResult.Applied(held))
        assertThat(lock.sets).isEmpty()
        assertThat(setId.withheld).isTrue()
    }

    @Test
    fun `a lock override that the phone dropped shows as partial and the next hold sets it again`() = runTest {
        full.apply(plan(free, held), TxnId(1))
        lock.lock = 1 // The phone process restarted and dropped the override.

        assertThat(full.observe(target).value).isEqualTo(SuplAgpsAction.PARTIAL)
        assertThat(full.apply(plan(SuplAgpsAction.PARTIAL, held), TxnId(2))).isEqualTo(ApplyResult.Applied(held))
        assertThat(lock.lock).isEqualTo(3)
        assertThat(store.state?.niLockStock).isEqualTo(1)
    }

    @Test
    fun `a refused lock change keeps no stored lock`() = runTest {
        lock.result = ControlResult.Failed("test")

        assertThat(full.apply(plan(free, held), TxnId(1))).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(store.state?.niLockStock).isNull()
    }

    @Test
    fun `strip holds only the SET ID and releases the parts of off`() = runTest {
        full.apply(plan(free, held), TxnId(1))

        assertThat(full.apply(plan(held, strip), TxnId(2))).isEqualTo(ApplyResult.Applied(strip))
        assertThat(setId.withheld).isTrue()
        assertThat(agps.enabled).isTrue()
        assertThat(lock.lock).isEqualTo(1)

        assertThat(full.revert(record(held, strip))).isEqualTo(RevertResult.Reverted(held))
        assertThat(agps.enabled).isFalse()
        assertThat(lock.lock).isEqualTo(3)
    }

    @Test
    fun `strip is refused without a working hook and changes nothing`() = runTest {
        setId.status = HookModeStatus.UNRESOLVED

        val result = full.apply(plan(free, strip), TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(setId.sets).isEmpty()
        assertThat(store.state).isEqualTo(AgpsMemory())
        assertThat(action.preflight(plan(free, strip))).isNotEqualTo(dev.nightjar.mast.core.api.action.PreflightResult.Ready)
    }

    @Test
    fun `mode off skips a hook that does not work and holds the other parts`() = runTest {
        setId.status = HookModeStatus.ABSENT

        assertThat(full.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held))
        assertThat(setId.sets).isEmpty()
        assertThat(lock.lock).isEqualTo(3)
    }

    @Test
    fun `a SET ID hold that the hooks lost shows as partial`() = runTest {
        full.apply(plan(free, strip), TxnId(1))
        setId.withheld = false

        assertThat(full.observe(target).value).isEqualTo(SuplAgpsAction.PARTIAL)
    }

    @Test
    fun `a memory from before the new parts keeps its value`() {
        val legacy = AgpsMemory(stock = true, xtraOverlay = true)

        assertThat(SuplAgpsAction.valueFor(false, legacy, needsOverlay = true)).isEqualTo(held)
        assertThat(SuplAgpsAction.valueFor(true, legacy, needsOverlay = true)).isEqualTo(SuplAgpsAction.PARTIAL)
        assertThat(SuplAgpsAction.valueFor(true, AgpsMemory())).isEqualTo(free)
    }

    @Test
    fun `mode off turns A-GPS off and off puts it back`() = runTest {
        assertThat(action.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held))
        assertThat(agps.enabled).isFalse()

        assertThat(action.apply(plan(held, free), TxnId(2))).isEqualTo(ApplyResult.Applied(free))
        assertThat(agps.enabled).isTrue()
    }

    @Test
    fun `A-GPS that the user had off stays off after off`() = runTest {
        agps.enabled = false
        action.apply(plan(free, held), TxnId(1))

        assertThat(action.apply(plan(held, free), TxnId(2))).isEqualTo(ApplyResult.Applied(free))
        assertThat(agps.enabled).isFalse()
        assertThat(agps.sets).isEmpty()
    }

    @Test
    fun `off without a held setting plans nothing`() = runTest {
        agps.enabled = false

        assertThat(action.plan(DesiredState(target, free, "user"), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `a memory that cannot be read counts as empty and A-GPS turns off`() = runTest {
        store.state = null

        assertThat(action.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held))
        assertThat(agps.enabled).isFalse()
    }

    @Test
    fun `a memory that cannot be written still holds and says the old values were not saved`() = runTest {
        store.writable = false

        assertThat(action.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held, oldValueNotSaved = true))
        assertThat(agps.enabled).isFalse()
        // The process keeps what the file did not take, so off still puts A-GPS back.
        assertThat(action.apply(plan(held, free), TxnId(2))).isEqualTo(ApplyResult.Applied(free))
        assertThat(agps.enabled).isTrue()
    }

    @Test
    fun `a revert to free with a memory that cannot be read has nothing to revert`() = runTest {
        action.apply(plan(free, held), TxnId(1))
        store.state = null

        assertThat(action.revert(record(free, held))).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun `a failed command keeps no memory`() = runTest {
        agps.result = ControlResult.Failed("test")

        assertThat(action.apply(plan(free, held), TxnId(1))).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(store.state?.stock).isNull()
    }

    @Test
    fun `a revert puts the recorded setting back`() = runTest {
        action.apply(plan(free, held), TxnId(1))

        assertThat(action.revert(record(free, held))).isEqualTo(RevertResult.Reverted(free))
        assertThat(agps.enabled).isTrue()
    }

    private class FakeOverlay(var reply: OverlayReply = OverlayReply.Done(emptyMap())) : ModuleOverlayPort {
        val calls = mutableListOf<String>()

        override suspend fun set(name: String, values: Map<String, String>, txn: TxnId): OverlayReply {
            calls += "set:$name:${values.keys.sorted().joinToString(",")}"
            return reply
        }

        override suspend fun clear(name: String, txn: TxnId): OverlayReply {
            calls += "clear:$name"
            return reply
        }
    }

    @Test
    fun `mode off also sets the XTRA overlay and off removes it`() = runTest {
        val overlay = FakeOverlay()
        val withOverlay = SuplAgpsAction(agps, store, overlay)

        assertThat(withOverlay.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held))
        assertThat(overlay.calls).containsExactly("set:gps_conf:XTRA_SERVER_1,XTRA_SERVER_2,XTRA_SERVER_3")
        assertThat(store.state?.xtraOverlay).isTrue()

        assertThat(withOverlay.apply(plan(held, free), TxnId(2))).isEqualTo(ApplyResult.Applied(free))
        assertThat(overlay.calls.last()).isEqualTo("clear:gps_conf")
        assertThat(store.state).isEqualTo(AgpsMemory())
        assertThat(agps.enabled).isTrue()
    }

    @Test
    fun `without the boot module the A-GPS part alone holds`() = runTest {
        val withOverlay = SuplAgpsAction(agps, store, FakeOverlay(OverlayReply.Unavailable("no_module")))

        assertThat(withOverlay.apply(plan(free, held), TxnId(1))).isEqualTo(ApplyResult.Applied(held))
        assertThat(withOverlay.observe(target).value).isEqualTo(held)
    }

    @Test
    fun `a failed overlay puts A-GPS back on and the next hold applies every part`() = runTest {
        val overlay = FakeOverlay(OverlayReply.Failed("write_failed"))
        val withOverlay = SuplAgpsAction(agps, store, overlay)

        assertThat(withOverlay.apply(plan(free, held), TxnId(1))).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(agps.enabled).isTrue()
        assertThat(agps.sets).containsExactly(false, true).inOrder()
        assertThat(store.state?.stock).isNull()
        assertThat(withOverlay.observe(target).value).isEqualTo(free)

        overlay.reply = OverlayReply.Done(emptyMap())
        val change = withOverlay.plan(DesiredState(target, held, "user"), withOverlay.observe(target))
        assertThat(change).isInstanceOf(PlanOutcome.Change::class.java)
        val next = (change as PlanOutcome.Change).plan
        assertThat(withOverlay.apply(next, TxnId(2))).isEqualTo(ApplyResult.Applied(held))
    }

    @Test
    fun `a refused overlay leaves A-GPS as it was and reports the refusal`() = runTest {
        val overlay = FakeOverlay(OverlayReply.Refused("not_text"))
        val withOverlay = SuplAgpsAction(agps, store, overlay)

        val result = withOverlay.apply(plan(free, held), TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(agps.enabled).isTrue()
        assertThat(store.state?.stock).isNull()
        assertThat(store.state?.mode).isNull()
        assertThat(withOverlay.observe(target).value).isEqualTo(free)
    }

    @Test
    fun `a failed lock after a set overlay puts A-GPS back on and off still clears the overlay`() = runTest {
        val overlay = FakeOverlay()
        lock.result = ControlResult.Failed("test")
        val both = SuplAgpsAction(agps, store, overlay, niLock = lock)

        assertThat(both.apply(plan(free, held), TxnId(1))).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(agps.enabled).isTrue()
        assertThat(store.state?.xtraOverlay).isTrue()
        assertThat(both.observe(target).value).isEqualTo(SuplAgpsAction.PARTIAL)

        overlay.reply = OverlayReply.Done(emptyMap())
        assertThat(both.apply(plan(SuplAgpsAction.PARTIAL, free), TxnId(2))).isEqualTo(ApplyResult.Applied(free))
        assertThat(overlay.calls.last()).isEqualTo("clear:gps_conf")
        assertThat(agps.enabled).isTrue()
    }

    @Test
    fun `A-GPS that cannot be put back keeps the stock value so off turns it on`() = runTest {
        val overlay = FakeOverlay(OverlayReply.Refused("not_text"))
        val withOverlay = SuplAgpsAction(agps, store, overlay)
        val flaky = object : AgpsSettingPort {
            override suspend fun isEnabled(): Boolean = agps.isEnabled()
            override suspend fun set(enabled: Boolean): ControlResult =
                if (enabled) ControlResult.Failed("test") else agps.set(enabled)
        }
        val stuck = SuplAgpsAction(flaky, store, overlay)

        assertThat(stuck.apply(plan(free, held), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(agps.enabled).isFalse()
        assertThat(store.state?.stock).isTrue()

        assertThat(withOverlay.apply(plan(SuplAgpsAction.PARTIAL, free), TxnId(2))).isEqualTo(ApplyResult.Applied(free))
        assertThat(agps.enabled).isTrue()
    }

    @Test
    fun `an overlay that the bridge did not confirm keeps the memory for a later clear`() = runTest {
        val overlay = FakeOverlay()
        val withOverlay = SuplAgpsAction(agps, store, overlay)
        withOverlay.apply(plan(free, held), TxnId(1))

        overlay.reply = OverlayReply.Unknown("silent")
        assertThat(withOverlay.revert(record(free, held))).isInstanceOf(RevertResult.Uncertain::class.java)
        assertThat(store.state?.xtraOverlay).isTrue()
    }
}
