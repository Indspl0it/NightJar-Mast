package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.core.api.fakes.plugin.ActionStep
import dev.nightjar.mast.core.api.fakes.plugin.ActionFault
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.fakes.plugin.FakeActionPlugin
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.service.FakeHealthRegistry
import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.fakes.store.FakePolicyStateStore
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.control.DriftCause
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.core.api.security.NjLog
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.EnforcementEvent
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiffReconcilerTest {
    private val sim0 = SimSlot(0)
    private var wallMs = 1_800_000_000_000L

    private val clock = object : PolicyClock {
        override fun wallMs(): Long = this@DiffReconcilerTest.wallMs

        override fun elapsedNs(): Long = 0L
    }

    /** Counts every journal write, so a test can show that a run wrote nothing. */
    private class CountingJournal(val inner: FakeJournalStore = FakeJournalStore()) : JournalStore by inner {
        var writes = 0

        override suspend fun begin(record: JournalRecord): Boolean {
            writes++
            return inner.begin(record)
        }

        override suspend fun transition(
            txn: TxnId,
            state: JournalState,
            atMs: Long,
            readback: String?,
            abortReason: String?,
        ): Boolean {
            writes++
            return inner.transition(txn, state, atMs, readback, abortReason)
        }
    }

    /**
     * Stands in for the enforcement runtime: it journals and commits the change and sets the value
     * of the fake action. The reconciler never writes itself.
     */
    private inner class FakeRuntime(private val journal: FakeJournalStore) : PlanExecutor {
        val calls = mutableListOf<Pair<String, DesiredState>>()
        private var next = 1L

        /** When set, every change gives this result and writes nothing. */
        var result: ExecutionResult? = null

        override suspend fun execute(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult {
            calls += action.meta.id to desired
            result?.let { return it }
            (action as? LeftoverAction)?.leftover = false
            val fake = (action as? LeftoverAction)?.inner ?: action as FakeActionPlugin
            val before = fake.valueOf(desired.target)
            val txn = TxnId(next++)
            journal.begin(
                JournalRecord(
                    txnId = txn,
                    featureId = action.featureId,
                    actionId = action.meta.id,
                    mechanism = fake.mechanism,
                    target = desired.target.featureId,
                    sim = desired.target.sim,
                    prevValue = before.value,
                    prevAbsent = before.absent,
                    newValue = desired.value,
                    state = JournalState.BEGUN,
                    trigger = trigger,
                    begunMs = wallMs,
                ),
            )
            fake.setValue(desired.target, desired.value)
            journal.transition(txn, JournalState.COMMITTED, wallMs)
            return ExecutionResult.Committed
        }

        /** The switch-offs, by action ID and trigger. */
        val reverts = mutableListOf<Pair<String, String>>()

        /**
         * Stands in for the journal revert: every open change of the setting goes back to the
         * previous value of the oldest one and is marked reverted. No open change writes nothing.
         */
        override suspend fun executeToStock(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult {
            reverts += action.meta.id to trigger
            result?.let { return it }
            val fake = (action as? LeftoverAction)?.inner ?: action as FakeActionPlugin
            val open = journal.newestFirst(Int.MAX_VALUE, null).filter {
                it.actionId == action.meta.id && it.sim == desired.target.sim &&
                    it.state == JournalState.COMMITTED && it.revertOf == null
            }
            if (open.isEmpty()) return ExecutionResult.NoChange
            open.last().prevValue?.let { fake.setValue(desired.target, it) }
            open.forEach { journal.transition(it.txnId, JournalState.REVERTED, wallMs) }
            return ExecutionResult.Committed
        }
    }

    private val encoder = DesiredEncoder { _, entry ->
        when (entry.value) {
            "on" -> "01"
            "off" -> "00"
            else -> null
        }
    }

    private class Setup(
        val reconciler: DiffReconciler,
        val runtime: DiffReconcilerTest.FakeRuntime,
        val journal: CountingJournal,
        val policy: FakePolicyStateStore,
        val health: FakeHealthRegistry,
        val bus: FakeEventBus,
        val ledger: DriftLedger,
    )

    private class MemoryDriftStore(var snapshot: DriftSnapshot? = null) : DriftStateStore {
        override suspend fun load(): DriftSnapshot? = snapshot

        override suspend fun save(snapshot: DriftSnapshot) {
            this.snapshot = snapshot
        }
    }

    private fun setup(
        actions: List<ActionPlugin>,
        driftStore: DriftStateStore = MemoryDriftStore(),
        paused: suspend () -> Boolean = { false },
        userChanges: UserChangeLedger = UserChangeLedger(),
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        restartRequired: Set<String> = emptySet(),
    ): Setup {
        val journal = CountingJournal()
        val runtime = FakeRuntime(journal.inner)
        val policy = FakePolicyStateStore()
        val health = FakeHealthRegistry()
        val bus = FakeEventBus()
        val ledger = DriftLedger(driftStore)
        val reconciler = DiffReconciler(
            actions.toSet(), policy, journal, encoder, runtime, ledger, health, bus, clock, paused,
            userChanges = userChanges,
            dispatcher = dispatcher,
            restartRequired = { restartRequired },
        )
        return Setup(reconciler, runtime, journal, policy, health, bus, ledger)
    }

    private suspend fun Setup.want(feature: String, value: String) {
        val others = policy.desired().filterNot { it.featureId == feature }
        policy.replaceDesired(others + DesiredStateEntry(sim0, feature, value, "level:guard", wallMs))
    }

    private fun action(feature: String, sensitive: Boolean = false, mechanism: String = "setting") =
        FakeActionPlugin(featureId = feature, mechanism = mechanism)

    private val causes = setOf(TriggerCause.USER)

    private suspend fun Setup.records(): List<JournalRecord> = journal.inner.newestFirst(Int.MAX_VALUE, null)

    /**
     * An action that keeps state from its change after the value went back to off (saved values or
     * a recorded mode, as the root toggles, the N1 mode and the OEM modes do). Its plan then asks for
     * a change to off although the value already reads off; that change clears the state.
     */
    private class LeftoverAction(val inner: FakeActionPlugin, var leftover: Boolean = true) : ActionPlugin by inner {
        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
            if (leftover && desired.value == "00" && actual.value == desired.value) {
                return PlanOutcome.Change(Plan(desired.target, null, true, desired.value, inner.mechanism, risky = true))
            }
            return inner.plan(desired, actual)
        }
    }

    @Test
    fun `an off value with state left in the action reaches the action's plan and clears it`() = runTest {
        val toggle = LeftoverAction(action("volte_vowifi_kill"))
        toggle.inner.setValue(Target("volte_vowifi_kill", sim0), "00")
        val s = setup(emptyList()).let { base ->
            val reconciler = DiffReconciler(
                setOf<ActionPlugin>(toggle), base.policy, base.journal, encoder, base.runtime, base.ledger, base.health,
                base.bus, clock, dispatcher = Dispatchers.Unconfined,
            )
            Setup(reconciler, base.runtime, base.journal, base.policy, base.health, base.bus, base.ledger)
        }
        s.want("volte_vowifi_kill", "off")

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(s.runtime.calls.map { it.first }).containsExactly(toggle.meta.id)
        assertThat(toggle.leftover).isFalse()
        assertThat(report.executed[toggle.meta.id]).isEqualTo(ExecutionResult.Committed)
        // The next pass closes the clean-up record through the journal and writes no value.
        s.reconciler.reconcile(sim0, causes)
        assertThat(s.runtime.reverts.map { it.first }).containsExactly(toggle.meta.id)
        assertThat(s.records().map { it.state }.toSet()).containsExactly(JournalState.REVERTED)
        // Nothing is left: a third pass does nothing.
        s.reconciler.reconcile(sim0, causes)
        assertThat(s.runtime.calls).hasSize(1)
        assertThat(s.runtime.reverts).hasSize(1)
    }

    @Test
    fun `an open change with state left in the action clears the state, then reverts the chain`() = runTest {
        val toggle = LeftoverAction(action("volte_vowifi_kill"), leftover = false)
        toggle.inner.setValue(Target("volte_vowifi_kill", sim0), "00")
        val s = setup(emptyList()).let { base ->
            val reconciler = DiffReconciler(
                setOf<ActionPlugin>(toggle), base.policy, base.journal, encoder, base.runtime, base.ledger, base.health,
                base.bus, clock, dispatcher = Dispatchers.Unconfined,
            )
            Setup(reconciler, base.runtime, base.journal, base.policy, base.health, base.bus, base.ledger)
        }
        s.want("volte_vowifi_kill", "on")
        s.reconciler.reconcile(sim0, causes)
        // A modem restart put the off value back; the action still holds the values it saved.
        toggle.inner.setValue(Target("volte_vowifi_kill", sim0), "00")
        toggle.leftover = true

        s.want("volte_vowifi_kill", "off")
        s.reconciler.reconcile(sim0, causes)

        assertThat(toggle.leftover).isFalse()
        assertThat(s.runtime.calls.map { it.second.value }).containsExactly("01", "00").inOrder()
        assertThat(s.runtime.reverts.map { it.first }).containsExactly(toggle.meta.id)
        assertThat(s.records().filter { it.revertOf == null }.map { it.state }.toSet()).containsExactly(JournalState.REVERTED)
    }

    @Test
    fun `an open change without a saved stock value is switched off with the off value`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "01")
        val s = setup(listOf(block))
        // The change applied while the old value could not be read.
        s.journal.inner.begin(
            JournalRecord(
                txnId = TxnId(500), featureId = "block_2g", actionId = block.meta.id, mechanism = block.mechanism,
                target = "block_2g", sim = sim0, prevValue = null, newValue = "01", state = JournalState.BEGUN,
                trigger = "user", begunMs = wallMs,
            ),
        )
        s.journal.inner.transition(TxnId(500), JournalState.COMMITTED, wallMs)
        s.want("block_2g", "off")

        s.reconciler.reconcile(sim0, causes)

        assertThat(s.runtime.reverts).isEmpty()
        assertThat(s.runtime.calls.map { it.second.value }).containsExactly("00")
        assertThat(block.valueOf(Target("block_2g", sim0)).value).isEqualTo("00")
        // The value reads off now: the next pass writes nothing more.
        s.reconciler.reconcile(sim0, causes)
        assertThat(s.runtime.calls).hasSize(1)
    }

    @Test
    fun `leaving a level reverts its change through the journal to the saved stock value`() = runTest {
        val block = action("block_2g")
        // The carrier's own value is not the off value of the encoding: a forward write of "off" would not restore it.
        block.setValue(Target("block_2g", sim0), "02")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        assertThat(block.valueOf(Target("block_2g", sim0)).value).isEqualTo("01")

        // The new level wants the feature off.
        s.want("block_2g", "off")
        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(s.runtime.reverts.map { it.first }).containsExactly(block.meta.id)
        assertThat(report.executed[block.meta.id]).isEqualTo(ExecutionResult.Committed)
        assertThat(block.valueOf(Target("block_2g", sim0)).value).isEqualTo("02")
        // No forward write of the off value: the only forward change is the one that turned it on, now closed.
        assertThat(s.runtime.calls).hasSize(1)
        assertThat(s.records().single().state).isEqualTo(JournalState.REVERTED)
        // The next pass finds nothing open and does nothing.
        s.reconciler.reconcile(sim0, causes)
        assertThat(s.runtime.reverts).hasSize(1)
    }

    @Test
    fun `an off feature that NightJar never changed is left as the phone has it`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "02")
        val s = setup(listOf(block))
        s.want("block_2g", "off")

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.executed).isEmpty()
        assertThat(report.skipped).isEmpty()
        assertThat(s.runtime.reverts).isEmpty()
        assertThat(s.runtime.calls).isEmpty()
        assertThat(s.journal.writes).isEqualTo(0)
        assertThat(block.valueOf(Target("block_2g", sim0)).value).isEqualTo("02")
    }

    @Test
    fun `an open change whose setting already reads the off value is still closed in the journal`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        // Something outside NightJar (a modem restart) put the stock value back; the change is still open.
        block.setValue(Target("block_2g", sim0), "00")

        s.want("block_2g", "off")
        s.reconciler.reconcile(sim0, causes)

        assertThat(s.runtime.reverts.map { it.first }).containsExactly(block.meta.id)
        assertThat(s.records().single().state).isEqualTo(JournalState.REVERTED)
    }

    @Test
    fun `a pause holds an automatic revert and a change of the user ends it`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        var pausedNow = false
        val users = UserChangeLedger()
        val s = setup(listOf(block), paused = { pausedNow }, userChanges = users)
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        pausedNow = true
        s.want("block_2g", "off")

        val held = s.reconciler.reconcile(sim0, causes)
        assertThat(held.skipped[block.meta.id]).isEqualTo(SkipReason.PAUSED)
        assertThat(s.runtime.reverts).isEmpty()

        users.markSim(sim0)
        s.reconciler.reconcile(sim0, causes)
        assertThat(s.runtime.reverts).containsExactly(block.meta.id to UserChangeLedger.USER_TRIGGER)
        assertThat(block.valueOf(Target("block_2g", sim0)).value).isEqualTo("00")
    }

    @Test
    fun `the open change rule matches the journal revert`() {
        fun record(state: JournalState, prev: String? = "00", readback: String? = null, revertOf: TxnId? = null) = JournalRecord(
            txnId = TxnId(7), featureId = "block_2g", actionId = "a", mechanism = "setting", target = "block_2g",
            sim = sim0, prevValue = prev, prevAbsent = false, newValue = "01", state = state, trigger = "user",
            begunMs = 1L, readback = readback, revertOf = revertOf,
            committedMs = if (state == JournalState.COMMITTED) 2L else null,
            revertedMs = if (state == JournalState.REVERTED) 3L else null,
            abortReason = if (state == JournalState.ABORTED) "refused" else null,
        )
        assertThat(DiffReconciler.isOpenChange(record(JournalState.COMMITTED))).isTrue()
        assertThat(DiffReconciler.isOpenChange(record(JournalState.COMMITTED, revertOf = TxnId(3)))).isFalse()
        assertThat(DiffReconciler.isOpenChange(record(JournalState.REVERTED))).isFalse()
        assertThat(DiffReconciler.isOpenChange(record(JournalState.ABORTED))).isFalse()
        assertThat(DiffReconciler.isOpenChange(record(JournalState.BEGUN))).isFalse()
        // A failed change that wrote another value is open; one that left the previous value, or wrote nothing known, is not.
        assertThat(DiffReconciler.isOpenChange(record(JournalState.FAILED, readback = "03"))).isTrue()
        assertThat(DiffReconciler.isOpenChange(record(JournalState.FAILED, readback = "00"))).isFalse()
        assertThat(DiffReconciler.isOpenChange(record(JournalState.FAILED, readback = null))).isFalse()
        assertThat(DiffReconciler.isOpenChange(record(JournalState.FAILED, prev = null, readback = "03"))).isFalse()
    }

    @Test
    fun `desired equal to actual hands over nothing and writes nothing`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "01")
        val other = action("unknown_towers")
        val s = setup(listOf(block, other))
        s.want("block_2g", "on")
        val report = s.reconciler.reconcile(sim0, causes)
        assertThat(report.observed).containsExactly(block.meta.id, other.meta.id)
        assertThat(report.executed).isEmpty()
        assertThat(report.skipped).isEmpty()
        assertThat(report.drifts).isEmpty()
        assertThat(s.runtime.calls).isEmpty()
        assertThat(s.journal.writes).isEqualTo(0)
        // A second run is the same: the reconciler is idempotent.
        s.reconciler.reconcile(sim0, causes)
        assertThat(s.journal.writes).isEqualTo(0)
    }

    @Test
    fun `a wanted protective feature without an action is reported, not dropped silently`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "01")
        val s = setup(listOf(block))
        val reconciler = DiffReconciler(
            setOf(block), s.policy, s.journal, encoder, s.runtime, s.ledger, s.health, s.bus, clock,
            isEnforcement = { it != "validated_detectors" },
            // The same injected dispatcher as setup(): a real dispatcher under the virtual-time call timeout races it.
            dispatcher = Dispatchers.Unconfined,
        )
        s.want("block_2g", "on")
        s.want("disable_mdt", "on")
        s.want("lpp_gating", "off")
        s.want("crash_cell_quarantine", "suggest")
        s.want("validated_detectors", "on")

        val report = reconciler.reconcile(sim0, causes)

        assertThat(report.unhandled).containsExactly("disable_mdt")
        val health = s.health.statuses.value[DiffReconciler.HEALTH_ACTIONS_COMPONENT]
        assertThat(health?.state).isEqualTo(SourceState.NOT_AVAILABLE)
        assertThat(health?.reasonKey).isEqualTo(DiffReconciler.HEALTH_NO_ACTION)
        assertThat(s.runtime.calls).isEmpty()

        s.want("disable_mdt", "off")
        assertThat(reconciler.reconcile(sim0, causes).unhandled).isEmpty()
        assertThat(s.health.statuses.value[DiffReconciler.HEALTH_ACTIONS_COMPONENT]?.state).isEqualTo(SourceState.LIVE)
    }

    @Test
    fun `a needed change goes to the enforcement runtime with the run trigger`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        val report = s.reconciler.reconcile(sim0, setOf(TriggerCause.BOOT, TriggerCause.USER))
        assertThat(report.executed).containsExactly(block.meta.id, ExecutionResult.Committed)
        assertThat(s.runtime.calls.single().second.value).isEqualTo("01")
        assertThat(s.journal.inner.newestFirst(1, null).single().trigger).isEqualTo("source:level:guard")
    }

    @Test
    fun `a change that the call check skipped is call held until a pass applies it`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.runtime.result = ExecutionResult.NotStarted(dev.nightjar.mast.core.api.service.control.CallContext.NO_CHANGE_DURING_CALL)

        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
        assertThat(s.reconciler.callHeld.value).containsExactly(CallHold("block_2g", sim0))
        assertThat(s.journal.inner.newestFirst(10, null)).isEmpty()

        s.runtime.result = null
        s.reconciler.reconcile(sim0, setOf(TriggerCause.CALL_ENDED))
        assertThat(s.reconciler.callHeld.value).isEmpty()
    }

    @Test
    fun `a pass for one SIM keeps the call holds of the other SIM`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.runtime.result = ExecutionResult.NotStarted(dev.nightjar.mast.core.api.service.control.CallContext.NO_CHANGE_DURING_CALL)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        s.runtime.result = null
        s.reconciler.reconcile(SimSlot(1), setOf(TriggerCause.DESIRED_STATE_CHANGED))

        assertThat(s.reconciler.callHeld.value).containsExactly(CallHold("block_2g", sim0))
    }

    @Test
    fun `the holds of a SIM that is not present end and the others stay`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.runtime.result = ExecutionResult.NotStarted(dev.nightjar.mast.core.api.service.control.CallContext.NO_CHANGE_DURING_CALL)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        s.reconciler.retainCallHolds(setOf(sim0))
        assertThat(s.reconciler.callHeld.value).containsExactly(CallHold("block_2g", sim0))

        s.reconciler.retainCallHolds(setOf(SimSlot(1)))
        assertThat(s.reconciler.callHeld.value).isEmpty()
    }

    @Test
    fun `a call hold ends when the change is no longer wanted`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.runtime.result = ExecutionResult.NotStarted(dev.nightjar.mast.core.api.service.control.CallContext.NO_CHANGE_DURING_CALL)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        s.want("block_2g", "off")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.CALL_ENDED))

        assertThat(s.reconciler.callHeld.value).isEmpty()
    }

    @Test
    fun `the user flag belongs to the feature and not to the pass`() = runTest {
        val block = action("block_2g")
        val volte = action("volte")
        block.setValue(Target("block_2g", sim0), "00")
        volte.setValue(Target("volte", sim0), "00")
        val userChanges = UserChangeLedger()
        val s = setup(listOf(block, volte), userChanges = userChanges)
        s.want("block_2g", "on")
        s.want("volte", "on")
        // The user switched one feature. An overlay and a drift repair share the pass.
        userChanges.markFeature("block_2g", sim0)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED, TriggerCause.TRIGGER))
        val triggers = s.journal.inner.newestFirst(10, null).associate { it.featureId to it.trigger }
        assertThat(triggers["block_2g"]).isEqualTo("user")
        assertThat(triggers["volte"]).isEqualTo("source:level:guard")
        // The mark ends when the change is applied.
        assertThat(userChanges.isUserChange("block_2g", sim0)).isFalse()
    }

    @Test
    fun `a user change runs at once with the user trigger and the mark ends with the pass`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val userChanges = UserChangeLedger()
        val s = setup(listOf(block), userChanges = userChanges)
        s.want("block_2g", "on")
        userChanges.markSim(sim0)
        assertThat(userChanges.isUserChange("block_2g", sim0)).isTrue()
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
        assertThat(s.journal.inner.newestFirst(1, null).single().trigger).isEqualTo("user")
        assertThat(userChanges.isUserChange("block_2g", sim0)).isFalse()
    }

    @Test
    fun `an external change is a drift event and is applied again when the preflight passes`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        block.setValue(target, "00")

        // A trigger that is not a reset: the drift is an outside change and counts. A reset cause
        // (an update, a modem restart) has its own tests below.
        val report = s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        val drift = report.drifts.single()
        assertThat(drift.report.cause).isEqualTo(DriftCause.EXTERNAL_CHANGE)
        assertThat(drift.report.desired).isEqualTo("01")
        assertThat(drift.report.actual.value).isEqualTo("00")
        assertThat(drift.trigger).containsExactly(TriggerCause.TRIGGER)
        assertThat(drift.recurrences).isEqualTo(1)
        assertThat(drift.notCounted).isNull()
        assertThat(report.executed).containsKey(block.meta.id)
        // The drift is an info enforcement event of phase drift, for the transaction whose value
        // changed. No generic drift event goes to the bus.
        // The first run committed transaction 1. The drift is found against it, before the change
        // is applied again as transaction 2.
        val committed = checkNotNull(s.journal.inner.get(TxnId(1)))
        val drifts = s.bus.publishedEvents.mapNotNull { it.enforcement_event }
            .filter { it.phase == EnforcementEvent.Phase.PHASE_DRIFT }
        assertThat(drifts).hasSize(1)
        val event = drifts.single()
        assertThat(event.feature_id).isEqualTo("block_2g")
        assertThat(event.action_id).isEqualTo(block.meta.id)
        assertThat(event.txn_id).isEqualTo(committed.txnId.value)
        assertThat(event.target).isEqualTo(committed.target)
        assertThat(s.bus.publishedEvents.mapNotNull { it.generic_event }).isEmpty()
    }

    @Test
    fun `a failed apply goes to the drift flow but not to the bus`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block))
        s.runtime.result = ExecutionResult.Failed("readback_mismatch")
        s.want("block_2g", "on")
        val seen = mutableListOf<DriftEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.reconciler.drifts.toList(seen) }

        s.reconciler.reconcile(sim0, causes)

        assertThat(seen.map { it.report.cause }).containsExactly(DriftCause.APPLY_FAILED)
        // The runtime publishes the failed step of its transaction. The reconciler adds nothing.
        assertThat(s.bus.publishedEvents).isEmpty()
    }

    @Test
    fun `a drift is not applied again when the preflight refuses`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        block.setValue(target, "00")
        block.available = false
        val report = s.reconciler.reconcile(sim0, causes)
        assertThat(report.drifts).hasSize(1)
        assertThat(report.skipped).containsExactly(block.meta.id, SkipReason.PREFLIGHT)
        assertThat(s.runtime.calls).hasSize(1)
        // The same drift found again is the same episode: it is not counted twice.
        assertThat(s.reconciler.reconcile(sim0, causes).drifts.single().recurrences).isEqualTo(1)
    }

    @Test
    fun `not available from the preflight of a hook action holds it for the hook and shows on the row`() = runTest {
        val supl = action("supl_block")
        supl.setValue(Target("supl_block", sim0), "00")
        supl.failAlways(ActionStep.PREFLIGHT, ActionFault.Fail("no hook"))
        val plain = setup(listOf(supl))
        plain.want("supl_block", "on")
        val reconciler = DiffReconciler(
            setOf(supl), plain.policy, plain.journal, encoder, plain.runtime, plain.ledger, plain.health, plain.bus,
            clock, isHookDependent = { true }, dispatcher = Dispatchers.Unconfined,
        )

        reconciler.heldFeatures.test {
            assertThat(awaitItem()).isEmpty()
            reconciler.reconcile(sim0, causes)
            assertThat(awaitItem()).containsExactly("supl_block", RefusalCause.HOOK_NOT_LINKED)
            // The event that links the hook clears the hold and the row follows.
            supl.clearFaults()
            reconciler.reconcile(sim0, setOf(TriggerCause.HOOK_READY))
            assertThat(awaitItem()).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the first reset puts the value back, the second in a row stops and reports it`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val store = MemoryDriftStore()
        val s = setup(listOf(block), driftStore = store)
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)

        wallMs += 60_000
        block.setValue(target, "00")
        val first = s.reconciler.reconcile(sim0, causes)
        assertThat(first.drifts.single().held).isFalse()
        assertThat(first.executed).containsKey(block.meta.id)
        // One reset holds nothing.
        assertThat(store.snapshot?.entries.orEmpty().mapNotNull { it.reason }).isEmpty()

        wallMs += 60_000
        block.setValue(target, "00")
        val second = s.reconciler.reconcile(sim0, causes)
        assertThat(second.drifts.single().held).isTrue()
        assertThat(second.executed).isEmpty()
        assertThat(second.skipped).containsExactly(block.meta.id, SkipReason.DRIFT_HOLD)
        assertThat(s.ledger.isHeld("block_2g", sim0)).isTrue()
        // The hold keeps its reason, so the screen can say that the phone resets the value.
        assertThat(store.snapshot!!.entries.single { it.featureId == "block_2g" }.reason)
            .isEqualTo(DriftLedger.REASON_PHONE_RESETS)
        // A hold is a normal state of the phone, not a fault: the policy stays live with the hold as a limit.
        val held = s.health.statuses.value[DiffReconciler.HEALTH_COMPONENT]
        assertThat(held?.state).isEqualTo(SourceState.LIVE)
        assertThat(held?.reasonKey).isEqualTo(DiffReconciler.HEALTH_DRIFT_HOLD)

        // Later passes keep the value as the phone left it, until the user changes it.
        wallMs += 60_000
        val third = s.reconciler.reconcile(sim0, causes)
        assertThat(third.executed).isEmpty()
        assertThat(third.skipped).containsExactly(block.meta.id, SkipReason.DRIFT_HOLD)
    }

    @Test
    fun `a change of the user ends a hold and applies at once`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val userChanges = UserChangeLedger()
        val s = setup(listOf(block), userChanges = userChanges)
        s.want("block_2g", "on")
        s.ledger.hold("block_2g", sim0, wallMs)
        assertThat(s.reconciler.reconcile(sim0, causes).skipped).containsExactly(block.meta.id, SkipReason.DRIFT_HOLD)

        userChanges.markFeature("block_2g", sim0)
        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.executed).containsKey(block.meta.id)
        assertThat(s.ledger.isHeld("block_2g", sim0)).isFalse()
        assertThat(s.journal.inner.newestFirst(1, null).single().trigger).isEqualTo("user")
    }

    @Test
    fun `two resets hold the feature however far apart they are`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        wallMs += 25L * 3_600_000
        block.setValue(target, "00")
        assertThat(s.reconciler.reconcile(sim0, causes).drifts.single().held).isFalse()

        wallMs += 25L * 3_600_000
        block.setValue(target, "00")
        assertThat(s.reconciler.reconcile(sim0, causes).drifts.single().held).isTrue()
    }

    @Test
    fun `a stored hold survives a restart`() = runTest {
        val store = MemoryDriftStore(
            DriftSnapshot(listOf(DriftEntry("block_2g", 0, listOf(wallMs), lastTxn = 9, heldSinceMs = wallMs))),
        )
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block), driftStore = store)
        s.want("block_2g", "on")
        assertThat(s.reconciler.reconcile(sim0, causes).skipped).containsExactly(block.meta.id, SkipReason.DRIFT_HOLD)
    }

    @Test
    fun `a stored hold of the removed signal loss rule is dropped on load`() = runTest {
        val store = MemoryDriftStore(
            DriftSnapshot(
                listOf(
                    DriftEntry(
                        "block_2g", 0, listOf(wallMs), lastTxn = 9, heldSinceMs = wallMs,
                        reason = DriftLedger.REMOVED_SIGNAL_LOSS_REASON,
                    ),
                ),
            ),
        )
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block), driftStore = store)
        s.want("block_2g", "on")
        assertThat(s.reconciler.reconcile(sim0, causes).executed).containsKey(block.meta.id)
    }

    @Test
    fun `an entry of an older ledger without drift times holds nothing`() = runTest {
        val store = MemoryDriftStore(
            DriftSnapshot(listOf(DriftEntry("block_2g", 0, emptyList(), lastTxn = 9))),
        )
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block), driftStore = store)
        s.want("block_2g", "on")
        assertThat(s.reconciler.reconcile(sim0, causes).executed).containsKey(block.meta.id)
    }

    @Test
    fun `the drift check finds the last record of an action behind many newer records`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        val last = s.journal.inner.newestFirst(1).single()
        // More newer records of another action than any fixed window.
        repeat(700) { index ->
            s.journal.inner.begin(
                last.copy(
                    txnId = TxnId(last.txnId.value + 10_000 + index),
                    actionId = "other_action",
                    featureId = "other",
                    state = JournalState.BEGUN,
                    committedMs = null,
                    begunMs = last.begunMs + 1 + index,
                ),
            )
        }
        // The value changed without NightJar.
        block.setValue(target, "ff")
        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.drifts.single().report.actual.value).isEqualTo("ff")
    }

    @Test
    fun `while the protection is paused no change runs, and it runs again after the pause`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        var paused = true
        val s = setup(listOf(block), paused = { paused })
        s.want("block_2g", "on")

        val report = s.reconciler.reconcile(sim0, causes)
        assertThat(report.skipped).containsExactly(block.meta.id, SkipReason.PAUSED)
        assertThat(s.runtime.calls).isEmpty()
        assertThat(s.journal.writes).isEqualTo(0)

        paused = false
        s.reconciler.reconcile(sim0, causes)
        assertThat(block.valueOf(target).value).isEqualTo("01")
    }

    @Test
    fun `a switch-on and a switch-off run at once in the same pass`() = runTest {
        val block = action("block_2g")
        val towers = action("unknown_towers")
        block.setValue(Target("block_2g", sim0), "00")
        towers.setValue(Target("unknown_towers", sim0), "00")
        val s = setup(listOf(block, towers))
        // A switch-off reverts a NightJar change, so block 2G is turned on first.
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, causes)
        s.want("block_2g", "off")
        s.want("unknown_towers", "on")

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.executed).containsKey(block.meta.id)
        assertThat(s.runtime.reverts.map { it.first }).containsExactly(block.meta.id)
        assertThat(report.executed).containsKey(towers.meta.id)
        assertThat(report.skipped).isEmpty()
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `a pause that starts in the middle of a pass stops the actions that follow`() = runTest {
        val first = action("block_2g")
        val second = action("block_3g")
        first.setValue(Target("block_2g", sim0), "00")
        second.setValue(Target("block_3g", sim0), "00")
        // The state is read for each action. The pause starts after the first read.
        var reads = 0
        val s = setup(listOf(first, second), paused = { reads++ >= 1 })
        s.want("block_2g", "on")
        s.want("block_3g", "on")

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.skipped).containsExactly(second.meta.id, SkipReason.PAUSED)
        assertThat(s.runtime.calls.map { it.first }).containsExactly(first.meta.id)
        assertThat(second.valueOf(Target("block_3g", sim0)).value).isEqualTo("00")
    }

    @Test
    fun `a change of the user runs while the protection is paused`() = runTest {
        val block = action("block_2g")
        val volte = action("volte")
        block.setValue(Target("block_2g", sim0), "00")
        volte.setValue(Target("volte", sim0), "00")
        val userChanges = UserChangeLedger()
        val s = setup(listOf(block, volte), paused = { true }, userChanges = userChanges)
        s.want("block_2g", "on")
        s.want("volte", "on")
        userChanges.markFeature("block_2g", sim0)

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.executed).containsKey(block.meta.id)
        assertThat(report.skipped).containsExactly(volte.meta.id, SkipReason.PAUSED)
    }

    @Test
    fun `a paused state that cannot be read counts as paused`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block), paused = { throw IllegalStateException("synthetic") })
        s.want("block_2g", "on")

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.skipped).containsExactly(block.meta.id, SkipReason.PAUSED)
        assertThat(s.runtime.calls).isEmpty()
    }

    @Test
    fun `a paused state that cannot be read is reported and the report clears when it reads again`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        var broken = true
        val s = setup(listOf(block), paused = { if (broken) throw IllegalStateException("synthetic") else false })
        s.want("block_2g", "on")

        s.reconciler.reconcile(sim0, causes)
        s.reconciler.reconcile(sim0, causes)

        val degraded = s.health.statuses.value[DiffReconciler.HEALTH_PAUSED_COMPONENT]
        assertThat(degraded?.state).isEqualTo(SourceState.DEGRADED)
        assertThat(degraded?.reasonKey).isEqualTo(DiffReconciler.HEALTH_PAUSED_UNREADABLE)

        broken = false
        s.reconciler.reconcile(sim0, causes)

        assertThat(s.health.statuses.value[DiffReconciler.HEALTH_PAUSED_COMPONENT]?.state).isEqualTo(SourceState.LIVE)
    }

    @Test
    fun `an unreadable value is handed to the runtime and an unencoded value is skipped`() = runTest {
        val unknown = action("block_2g")
        unknown.setUnknown(Target("block_2g", sim0))
        val odd = action("unknown_towers")
        odd.setValue(Target("unknown_towers", sim0), "00")
        val s = setup(listOf(unknown, odd))
        s.want("block_2g", "on")
        s.want("unknown_towers", "detect")
        val report = s.reconciler.reconcile(sim0, causes)
        assertThat(report.skipped).containsExactly(odd.meta.id, SkipReason.NOT_ENCODED)
        assertThat(report.executed).containsKey(unknown.meta.id)
    }

    @Test
    fun `a suggestion that the action does not encode is no skip and plans nothing`() = runTest {
        // A one-shot button action (for example the call forwarding revert) encodes only "on"; its level
        // value "suggest" asks for no change, so the pass must not list it as not encoded at every run.
        val button = action("forwarding_revert")
        button.setValue(Target("forwarding_revert", sim0), "01")
        val s = setup(listOf(button))
        s.want("forwarding_revert", "suggest")
        val report = s.reconciler.reconcile(sim0, causes)
        assertThat(report.skipped).doesNotContainKey(button.meta.id)
        assertThat(report.executed).isEmpty()
    }

    @Test
    fun `an unavailable feature is skipped as unavailable with its reason`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "unavailable:install_level:L2")

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.skipped).containsExactly(block.meta.id, SkipReason.UNAVAILABLE)
        assertThat(report.unavailable).containsExactly(block.meta.id, "install_level:L2")
        assertThat(s.journal.writes).isEqualTo(0)
    }

    // ---------------------------------------------------------------------------------------------
    // A radio change is never held back for the state of the SIM

    @Test
    fun `a radio change goes on at once whatever the service state of the SIM`() = runTest {
        val radio = action("block_2g", mechanism = "user_reason_mask")
        radio.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(radio))
        s.want("block_2g", "on")

        val report = s.reconciler.reconcile(sim0, causes)

        assertThat(report.executed).containsExactly(radio.meta.id, ExecutionResult.Committed)
    }

    // A refusal is remembered; only the event that can clear its cause asks again

    private fun hookRefusal() = ExecutionResult.Aborted(
        "apply_refused (not_available: hook_unresolved): the value did not change.",
        RefusalCause.HOOK_NOT_LINKED,
    )

    @Test
    fun `a hook refusal is not asked again on unrelated triggers`() = runTest {
        val block = action("supl_xtra_control")
        block.setValue(Target("supl_xtra_control", sim0), "00")
        val s = setup(listOf(block))
        s.runtime.result = hookRefusal()
        s.want("supl_xtra_control", "on")

        val first = s.reconciler.reconcile(sim0, setOf(TriggerCause.BOOT))
        assertThat(first.skipped).isEmpty()
        assertThat(s.runtime.calls).hasSize(1)

        val unrelated = listOf(
            TriggerCause.TRIGGER,
            TriggerCause.DESIRED_STATE_CHANGED,
        )
        for (cause in unrelated) {
            val report = s.reconciler.reconcile(sim0, setOf(cause))
            assertThat(report.skipped).containsExactly(block.meta.id, SkipReason.REFUSED)
            assertThat(report.unavailable[block.meta.id]).contains("hook_unresolved")
        }
        assertThat(s.runtime.calls).hasSize(1)
        assertThat(s.journal.writes).isEqualTo(0)
    }

    @Test
    fun `the hook ready event asks again and a success clears the refusal`() = runTest {
        val block = action("supl_xtra_control")
        block.setValue(Target("supl_xtra_control", sim0), "00")
        val s = setup(listOf(block))
        s.runtime.result = hookRefusal()
        s.want("supl_xtra_control", "on")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.BOOT))

        // The hook links: the change runs again, and now it goes through.
        s.runtime.result = null
        val report = s.reconciler.reconcile(sim0, setOf(TriggerCause.HOOK_READY))

        assertThat(s.runtime.calls).hasSize(2)
        assertThat(report.executed[block.meta.id]).isEqualTo(ExecutionResult.Committed)
        assertThat(report.skipped).isEmpty()
    }

    @Test
    fun `a new wanted value asks again although no clearing event came`() = runTest {
        val block = action("supl_xtra_control")
        block.setValue(Target("supl_xtra_control", sim0), "00")
        val s = setup(listOf(block))
        s.runtime.result = hookRefusal()
        s.want("supl_xtra_control", "on")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.BOOT))
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        assertThat(s.runtime.calls).hasSize(1)

        // The user turns the feature off, then on again: both are new decisions.
        s.want("supl_xtra_control", "off")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
        s.want("supl_xtra_control", "on")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        assertThat(s.runtime.calls).hasSize(2)
    }

    @Test
    fun `a capability change clears a refusal and a moved value is never remembered`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")

        // The value moved before apply: not a standing cause, so every pass tries again.
        s.runtime.result = ExecutionResult.Aborted("expected_previous: the value changed before apply.", RefusalCause.VALUE_MOVED)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        assertThat(s.runtime.calls).hasSize(2)

        s.runtime.result = ExecutionResult.Aborted("the text can change", RefusalCause.CAPABILITY_MISSING)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        assertThat(s.runtime.calls).hasSize(3)

        s.reconciler.reconcile(sim0, setOf(TriggerCause.CAPABILITY_CHANGED))
        assertThat(s.runtime.calls).hasSize(4)
    }

    @Test
    fun `a failed write is not tried again until the user or a restart asks`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")

        s.runtime.result = ExecutionResult.Aborted("write failed", RefusalCause.APPLY_FAILED)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))
        assertThat(s.runtime.calls).hasSize(1)

        s.reconciler.reconcile(sim0, setOf(TriggerCause.USER))
        assertThat(s.runtime.calls).hasSize(2)
    }

    @Test
    fun `a phone that is not ready is tried again on the phone ready pass`() = runTest {
        val hints = action("block_2g")
        hints.setValue(Target("block_2g", sim0), "00")
        val s = setup(listOf(hints))
        s.want("block_2g", "on")

        // The phone process restarts: the runtime refuses before any journal entry, cause "not ready".
        s.runtime.result = ExecutionResult.Aborted("action_preflight: not_available: phone_not_ready: test", RefusalCause.NOT_READY)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.SIM_CHANGED))
        assertThat(s.runtime.calls).hasSize(1)

        // The phone is ready again: its event runs the change. A "capability missing" cause would wait
        // for another event, so this pass proves that the cause is not standing.
        s.runtime.result = null
        s.reconciler.reconcile(sim0, setOf(TriggerCause.PHONE_READY))
        assertThat(s.runtime.calls).hasSize(2)
        assertThat(RefusalCause.NOT_READY.standing).isFalse()
    }

    @Test
    fun `a user change that is unavailable or held by a standing refusal settles its mark`() = runTest {
        val lpp = action("lpp_gating")
        val supl = action("supl_xtra_control")
        lpp.setValue(Target("lpp_gating", sim0), "00")
        supl.setValue(Target("supl_xtra_control", sim0), "00")
        val userChanges = UserChangeLedger()
        val s = setup(listOf(lpp, supl), userChanges = userChanges)
        s.want("lpp_gating", "unavailable:ctl.location.lpp:unavailable")
        s.want("supl_xtra_control", "on")
        userChanges.markFeature("lpp_gating", sim0)
        userChanges.markFeature("supl_xtra_control", sim0)
        s.runtime.result = ExecutionResult.Aborted("write failed", RefusalCause.APPLY_FAILED)

        val first = s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
        assertThat(first.userChange).isTrue()

        // Before the fix every later pass said user_change=yes although no user acted.
        val later = s.reconciler.reconcile(sim0, setOf(TriggerCause.CAPABILITY_CHANGED))
        assertThat(later.userChange).isFalse()
        assertThat(userChanges.isUserChange("lpp_gating", sim0)).isFalse()
        assertThat(userChanges.isUserChange("supl_xtra_control", sim0)).isFalse()
    }

    @Test
    fun `a refusal that is not standing keeps the user mark for the next pass`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val userChanges = UserChangeLedger()
        val s = setup(listOf(block), userChanges = userChanges)
        s.want("block_2g", "on")
        userChanges.markFeature("block_2g", sim0)
        s.runtime.result = ExecutionResult.Aborted("bridge_link: not_available", RefusalCause.NOT_READY)

        s.reconciler.reconcile(sim0, setOf(TriggerCause.USER))

        assertThat(userChanges.isUserChange("block_2g", sim0)).isTrue()
    }

    @Test
    fun `the waited capabilities are those of unavailable and capability-held features only`() = runTest {
        val lpp = action("lpp_gating")
        val inner = action("avoid_suspect_cell")
        val avoid = object : ActionPlugin by inner {
            override val meta = inner.meta.copy(requires = setOf(dev.nightjar.mast.dal.api.capability.CapabilityId("ctl.cell.avoid")))
        }
        lpp.setValue(Target("lpp_gating", sim0), "00")
        inner.setValue(Target("avoid_suspect_cell", sim0), "00")
        val s = setup(listOf(lpp, avoid))
        s.want("lpp_gating", "unavailable:ctl.location.lpp:unavailable")
        s.want("avoid_suspect_cell", "on")
        s.runtime.result = ExecutionResult.Aborted("the text can change", RefusalCause.CAPABILITY_MISSING)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.USER))
        assertThat(s.reconciler.capabilitiesWaitedFor()).containsExactly("ctl.location.lpp", "ctl.cell.avoid")
    }

    @Test
    fun `a failed write waits for the user and never for a capability`() = runTest {
        val inner = action("supl_xtra_control")
        val supl = object : ActionPlugin by inner {
            override val meta = inner.meta.copy(requires = setOf(dev.nightjar.mast.dal.api.capability.CapabilityId("ctl.gps_conf.overlay")))
        }
        inner.setValue(Target("supl_xtra_control", sim0), "00")
        val s = setup(listOf(supl))
        s.want("supl_xtra_control", "on")
        s.runtime.result = ExecutionResult.Aborted("write failed", RefusalCause.APPLY_FAILED)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.USER))
        assertThat(s.reconciler.capabilitiesWaitedFor()).isEmpty()
    }

    @Test
    fun `a refusal of one SIM does not stop the same feature on another SIM`() = runTest {
        val memo = RefusalMemo()
        memo.remember("block_2g", sim0, "01", RefusalCause.HOOK_NOT_LINKED, "any text", SkipReason.REFUSED)

        assertThat(memo.blocking("block_2g", sim0, "01", setOf(TriggerCause.TRIGGER))).isNotNull()
        assertThat(memo.blocking("block_2g", SimSlot(1), "01", setOf(TriggerCause.TRIGGER))).isNull()
    }

    @Test
    fun `the cause decides and the text never does`() = runTest {
        val block = action("supl_xtra_control")
        block.setValue(Target("supl_xtra_control", sim0), "00")
        val s = setup(listOf(block))
        s.want("supl_xtra_control", "on")
        // The text says hook, the cause says value moved: the cause wins, so the next pass tries again.
        s.runtime.result = ExecutionResult.Aborted("hook_unresolved", RefusalCause.VALUE_MOVED)
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        assertThat(s.runtime.calls).hasSize(2)
    }

    @Test
    fun `each cause is cleared by its own events only`() {
        assertThat(TriggerCause.HOOK_READY in RefusalCause.HOOK_NOT_LINKED.clearedBy).isTrue()
        assertThat(TriggerCause.HOOK_READY in RefusalCause.LOOP_GUARD.clearedBy).isFalse()
        assertThat(TriggerCause.TRIGGER in RefusalCause.CAPABILITY_MISSING.clearedBy).isFalse()
        assertThat(RefusalCause.entries.filter { !it.standing })
            .containsExactly(RefusalCause.VALUE_MOVED, RefusalCause.CHECK_ERROR, RefusalCause.NOT_READY)
    }

    @Test
    fun `an action call and the paused read run on the injected dispatcher and not on the caller`() = runTest {
        // A real thread runs the call, so the call timeout has to count real time: the test scheduler
        // would jump its virtual clock past the timeout while the thread still works.
        withContext(Dispatchers.Default) { pausedReadRunsOnTheInjectedDispatcher() }
    }

    private suspend fun pausedReadRunsOnTheInjectedDispatcher() {
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "reconcile-test-thread") }
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val block = action("block_2g")
            block.setValue(Target("block_2g", sim0), "00")
            var pausedThread: String? = null
            val s = setup(
                listOf(block),
                paused = {
                    pausedThread = Thread.currentThread().name
                    false
                },
                dispatcher = dispatcher,
            )
            s.want("block_2g", "on")

            s.reconciler.reconcile(sim0, setOf(TriggerCause.BOOT))

            assertThat(pausedThread).isEqualTo("reconcile-test-thread")
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun `a pass reports a change of the user and a pass without one reports none`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        val userChanges = UserChangeLedger()
        val s = setup(listOf(block), userChanges = userChanges)
        s.want("block_2g", "on")
        userChanges.markSim(sim0)

        val withUser = s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
        val without = s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        assertThat(withUser.userChange).isTrue()
        assertThat(without.userChange).isFalse()
    }

    @Test
    fun `each write is logged with the old and new value the mechanism and the result`() = runTest {
        val lines = mutableListOf<String>()
        val saved = NjLog.sink
        NjLog.sink = NjLog.Sink { _, tag, message -> lines += "$tag $message" }
        try {
            val block = action("block_2g")
            block.setValue(Target("block_2g", sim0), "00")
            val s = setup(listOf(block))
            s.want("block_2g", "on")

            s.reconciler.reconcile(sim0, setOf(TriggerCause.BOOT))

            val write = lines.single { it.startsWith("NjPolicy apply block_2g sim=0: 00 to 01 via ") }
            assertThat(write).endsWith("result=applied")
        } finally {
            NjLog.sink = saved
        }
    }

    @Test
    fun `a refusal is fresh in the pass that made it and not in a pass that only reads it back`() = runTest {
        val block = action("block_2g")
        block.setValue(Target("block_2g", sim0), "00")
        block.available = false
        val s = setup(listOf(block))
        s.want("block_2g", "on")

        val first = s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
        val second = s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        assertThat(first.skipped.values).containsExactly(SkipReason.PREFLIGHT)
        assertThat(first.freshRefusals.values).containsExactly(RefusalCause.CAPABILITY_MISSING)
        assertThat(second.skipped.values).containsExactly(SkipReason.PREFLIGHT)
        assertThat(second.freshRefusals).isEmpty()
        // A feature that the phone cannot do is unsupported: the change is not failed.
        assertThat(UserPassOutcomes.classify(first)).isEqualTo(PassOutcome.APPLIED)
        assertThat(UserPassOutcomes.classify(second)).isEqualTo(PassOutcome.APPLIED)
    }

    /**
     * The sequence seen on a phone: Block 2G applied, NightJar restarts the modem, the OEM pass
     * after the restart finds the stock value, the value goes back, the next modem restart resets it
     * at once. Both resets come from restarts, so the feature must not be held.
     */
    @Test
    fun `two resets by modem restarts put the value back and hold nothing`() = runTest {
        val lines = mutableListOf<String>()
        val saved = NjLog.sink
        NjLog.sink = NjLog.Sink { _, tag, message -> lines += "$tag $message" }
        try {
            val block = action("block_2g")
            val target = Target("block_2g", sim0)
            block.setValue(target, "00")
            val s = setup(listOf(block))
            s.want("block_2g", "on")
            s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

            // The pass at the restart event: the phone has not loaded the SIM yet, the value still reads applied.
            wallMs += 2_000
            assertThat(s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART)).drifts).isEmpty()
            // The SIM load put the stock value back; the OEM pass after the restart finds it.
            wallMs += 90_000
            block.setValue(target, "00")
            val first = s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))
            // The next modem restart resets the value that was put back, and its pass finds it at once.
            wallMs += 180_000
            block.setValue(target, "00")
            val second = s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))

            for (report in listOf(first, second)) {
                val drift = report.drifts.single()
                assertThat(drift.notCounted).isEqualTo(DriftExemption.RESTART)
                assertThat(drift.held).isFalse()
                assertThat(drift.recurrences).isEqualTo(0)
                assertThat(report.executed).containsKey(block.meta.id)
                assertThat(report.skipped).isEmpty()
            }
            assertThat(s.ledger.isHeld("block_2g", sim0)).isFalse()
            assertThat(block.valueOf(target).value).isEqualTo("01")
            // The drift still goes to the bus as context for the analyzers.
            val busDrifts = s.bus.publishedEvents.mapNotNull { it.enforcement_event }
                .filter { it.phase == EnforcementEvent.Phase.PHASE_DRIFT }
            assertThat(busDrifts).hasSize(2)
            // One line for each transaction tells the lab why the drift did not count.
            val notCounted = lines.filter { it.startsWith("NjPolicy drift block_2g sim=0: 01 to 00 not counted: restart") }
            assertThat(notCounted).hasSize(2)
        } finally {
            NjLog.sink = saved
        }
    }

    @Test
    fun `a restart-needed setting that the modem puts back at its start is not written again until the user asks`() =
        runTest {
            val lpp = action("lpp_gating")
            val target = Target("lpp_gating", sim0)
            lpp.setValue(target, "02")
            val s = setup(listOf(lpp), restartRequired = setOf("lpp_gating"))
            s.want("lpp_gating", "on")
            s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
            assertThat(lpp.valueOf(target).value).isEqualTo("01")
            val writes = s.records().size

            // The modem start writes its own value into the file.
            lpp.setValue(target, "02")
            val restart = s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))

            // Before the fix the pass wrote the value again, and the new write asked for one more modem restart.
            assertThat(restart.drifts.single().notCounted).isEqualTo(DriftExemption.RESTART)
            assertThat(restart.executed).doesNotContainKey(lpp.meta.id)
            assertThat(restart.skipped).containsEntry(lpp.meta.id, SkipReason.REFUSED)
            assertThat(s.records()).hasSize(writes)
            assertThat(lpp.valueOf(target).value).isEqualTo("02")
            // Later events do not write it either: the failure is reported, not repaired.
            val later = s.reconciler.reconcile(sim0, setOf(TriggerCause.PHONE_READY))
            assertThat(later.executed).doesNotContainKey(lpp.meta.id)

            // A tap of the user tries once more.
            val user = s.reconciler.reconcile(sim0, setOf(TriggerCause.USER))
            assertThat(user.executed).containsKey(lpp.meta.id)
            assertThat(lpp.valueOf(target).value).isEqualTo("01")
        }

    @Test
    fun `a setting that takes effect at once is still put back after a modem restart`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block), restartRequired = setOf("lpp_gating"))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        block.setValue(target, "00")
        val restart = s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))

        assertThat(restart.executed).containsKey(block.meta.id)
        assertThat(block.valueOf(target).value).isEqualTo("01")
    }

    @Test
    fun `an applied change of a feature that is unavailable now is closed with no write once it reads its old value`() =
        runTest {
            val lpp = action("lpp_gating")
            val target = Target("lpp_gating", sim0)
            lpp.setValue(target, "00")
            val s = setup(listOf(lpp))
            s.want("lpp_gating", "on")
            s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
            val writes = s.runtime.calls.size
            // An update drops the feature for this phone; the change stays applied.
            s.want("lpp_gating", "unavailable:ctl.location.lpp:unavailable")

            val still = s.reconciler.reconcile(sim0, setOf(TriggerCause.BOOT))
            assertThat(still.skipped).containsEntry(lpp.meta.id, SkipReason.UNAVAILABLE)
            assertThat(s.runtime.reverts).isEmpty()

            // The modem start puts the old value back. Before the fix the change stayed open and listed as applied.
            lpp.setValue(target, "00")
            val back = s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))

            assertThat(s.runtime.reverts.map { it.first }).containsExactly(lpp.meta.id)
            assertThat(back.executed).containsKey(lpp.meta.id)
            assertThat(s.runtime.calls).hasSize(writes)
            assertThat(s.records().filter { it.state == JournalState.COMMITTED && it.revertOf == null }).isEmpty()
            assertThat(lpp.valueOf(target).value).isEqualTo("00")
        }

    @Test
    fun `the user's off of a feature that is unavailable now puts its applied change back`() = runTest {
        val lpp = action("lpp_gating")
        val target = Target("lpp_gating", sim0)
        lpp.setValue(target, "00")
        val s = setup(listOf(lpp))
        s.want("lpp_gating", "on")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        // The merge gives the user's Off even while the feature is unavailable.
        s.want("lpp_gating", "off")
        val report = s.reconciler.reconcile(sim0, setOf(TriggerCause.USER))

        assertThat(s.runtime.reverts.map { it.first }).containsExactly(lpp.meta.id)
        assertThat(report.executed[lpp.meta.id]).isEqualTo(ExecutionResult.Committed)
        assertThat(lpp.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun `a value put back by a restart pass and reset by the SIM load does not count`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        // The modem restart reset the value before its pass; the pass puts it back before the SIM load.
        block.setValue(target, "00")
        val restart = s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))
        assertThat(restart.drifts.single().notCounted).isEqualTo(DriftExemption.RESTART)
        // The SIM load resets the write of the restart pass. A pass for another cause finds it.
        block.setValue(target, "00")
        val later = s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        assertThat(later.drifts.single().notCounted).isEqualTo(DriftExemption.RESTART)
        assertThat(later.executed).containsKey(block.meta.id)
        assertThat(s.ledger.isHeld("block_2g", sim0)).isFalse()
    }

    @Test
    fun `once the phone is ready two resets by the phone in a row hold the feature again`() = runTest {
        val block = action("block_2g")
        val target = Target("block_2g", sim0)
        block.setValue(target, "00")
        val s = setup(listOf(block))
        s.want("block_2g", "on")
        s.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))
        s.reconciler.reconcile(sim0, setOf(TriggerCause.MODEM_RESTART))
        // The SIM is registered again and the value survived the restart: the exposure ends.
        assertThat(s.reconciler.reconcile(sim0, setOf(TriggerCause.PHONE_READY)).drifts).isEmpty()

        block.setValue(target, "00")
        val first = s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
        assertThat(first.drifts.single().notCounted).isNull()
        assertThat(first.drifts.single().held).isFalse()
        block.setValue(target, "00")
        val second = s.reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))

        assertThat(second.drifts.single().notCounted).isNull()
        assertThat(second.drifts.single().held).isTrue()
        assertThat(second.skipped).containsExactly(block.meta.id, SkipReason.DRIFT_HOLD)
        assertThat(s.ledger.isHeld("block_2g", sim0)).isTrue()
    }

    @Test
    fun `a value that the action changes for its own condition is put back and never held`() = runTest {
        val wifi = action("volte_vowifi_kill")
        val target = Target("volte_vowifi_kill", sim0)
        wifi.setValue(target, "00")
        val plain = setup(listOf(wifi))
        plain.want("volte_vowifi_kill", "on")
        // The trusted Wi-Fi state of the action changed: it says so for the drift check.
        var conditionChanged = false
        val reconciler = DiffReconciler(
            setOf(wifi), plain.policy, plain.journal, encoder, plain.runtime, plain.ledger, plain.health, plain.bus,
            clock, dispatcher = Dispatchers.Unconfined,
            isOwnCondition = { action, _ -> conditionChanged && action.featureId == "volte_vowifi_kill" },
        )
        reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        conditionChanged = true
        repeat(3) {
            wallMs += 60_000
            wifi.setValue(target, "00")
            val report = reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER))
            assertThat(report.drifts.single().notCounted).isEqualTo(DriftExemption.OWN_CONDITION)
            assertThat(report.executed).containsKey(wifi.meta.id)
        }
        assertThat(plain.ledger.isHeld("volte_vowifi_kill", sim0)).isFalse()

        // A reset that the condition does not explain counts again.
        conditionChanged = false
        wifi.setValue(target, "00")
        assertThat(reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER)).drifts.single().held).isFalse()
        wifi.setValue(target, "00")
        assertThat(reconciler.reconcile(sim0, setOf(TriggerCause.TRIGGER)).drifts.single().held).isTrue()
    }
}
