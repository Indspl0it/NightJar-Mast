package dev.nightjar.mast.app.wiring.enforcement2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.control.RestoreProgress
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.journal.JournalStartupResolver
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.PreflightCheck
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.watchdog.BridgeLinkCheck
import dev.nightjar.mast.enforcement.watchdog.BridgeLinkEvent
import dev.nightjar.mast.enforcement.watchdog.BridgeLinkState
import dev.nightjar.mast.enforcement.watchdog.BridgeWatchdog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.util.Optional
import javax.inject.Provider

/**
 * The bridge link, the watchdog, restore everything and the enforcement control, with the real
 * enforcement classes over an in-memory journal and a fake action. All values are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EnforcementControlWiringTest {

    @Test
    fun `a lost bridge degrades the watchdog and refuses plans, a reconnect resolves the journal once`() = runTest {
        val h = WatchHarness(this)
        h.watchdog.start(backgroundScope)
        runCurrent()
        assertThat(h.watchdog.state.value).isInstanceOf(BridgeLinkState.Degraded::class.java)
        assertThat(h.execute("01")).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(h.action.value).isEqualTo("00")

        h.health.value = BridgeHealth(BridgeState.UP, sessionId = 1)
        runCurrent()
        assertThat(h.watchdog.state.value).isInstanceOf(BridgeLinkState.Connected::class.java)
        assertThat(h.journal.unresolvedCalls).isEqualTo(1)
        assertThat(h.execute("01")).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(h.action.value).isEqualTo("01")

        // A quiet but connected bridge stays connected: the client would mark it down otherwise.
        // No check-in: an hour of silence keeps the bridge connected.
        advanceTimeBy(3_600_000)
        runCurrent()
        assertThat(h.watchdog.state.value).isInstanceOf(BridgeLinkState.Connected::class.java)

        h.health.value = BridgeHealth(BridgeState.DOWN, reason = "synthetic")
        runCurrent()
        val lost = h.watchdog.state.value as BridgeLinkState.Degraded
        assertThat(lost.reason).isEqualTo(BridgeWatchdog.SOCKET_CLOSED)
        val refused = h.execute("00")
        assertThat(refused).isInstanceOf(TransactionOutcome.Aborted::class.java)
        // Frozen, not reverted: the committed change stays.
        assertThat(h.action.value).isEqualTo("01")

        // The watchdog asks for restarts while the bridge is lost.
        advanceTimeBy(1_500)
        runCurrent()
        assertThat(h.restarts).isAtLeast(1)

        h.health.value = BridgeHealth(BridgeState.UP, sessionId = 2)
        runCurrent()
        assertThat(h.watchdog.state.value).isInstanceOf(BridgeLinkState.Connected::class.java)
        assertThat(h.journal.unresolvedCalls).isEqualTo(2)
        advanceTimeBy(30_000)
        runCurrent()
        assertThat(h.journal.unresolvedCalls).isEqualTo(2)
    }

    @Test
    fun `the link sends nothing before the first up and reads a new session as lost then connected`() = runTest {
        val health = MutableStateFlow(BridgeHealth(BridgeState.UNKNOWN))
        val link = ClientBridgeLink(health, MutableStateFlow(0L), restart = {})
        val seen = ArrayList<BridgeLinkEvent>()
        backgroundScope.launch { link.events.collect { seen += it } }
        runCurrent()
        health.value = BridgeHealth(BridgeState.REFUSED, reason = "synthetic")
        runCurrent()
        assertThat(seen).isEmpty()

        health.value = BridgeHealth(BridgeState.UP, sessionId = 1)
        runCurrent()
        health.value = BridgeHealth(BridgeState.UP, sessionId = 2)
        runCurrent()
        health.value = BridgeHealth(BridgeState.STOPPED)
        runCurrent()
        assertThat(seen.filter { it != BridgeLinkEvent.Alive }).containsExactly(
            BridgeLinkEvent.Connected,
            BridgeLinkEvent.Lost(ClientBridgeLink.SESSION_CHANGED),
            BridgeLinkEvent.Connected,
            BridgeLinkEvent.Lost(ClientBridgeLink.STOPPED),
        ).inOrder()

        // No alive signal after the loss.
        val count = seen.size
        advanceTimeBy(20_000)
        runCurrent()
        assertThat(seen.size).isEqualTo(count)
    }

    @Test
    fun `restore everything runs through the enforcement module`() = runTest {
        val journal = MemoryJournal()
        val action = FakeAction(value = "01")
        journal.records[TxnId(100)] = committed(TxnId(100))
        val restore = RestoreEverything(
            journal = journal,
            actions = setOf(action),
            pause = Optional.empty(),
            clock = TestClock(this),
            log = AndroidEnforcementLog(),
        )
        val control = control(restore = { restore.restoreEverything() })

        val progress = control.restoreEverything().toList()
        val last = progress.last()
        assertThat(last.finished).isTrue()
        assertThat(last.total).isEqualTo(1)
        assertThat(last.reverted).isEqualTo(1)
        assertThat(last.failed).isEmpty()
        assertThat(action.value).isEqualTo("00")
        assertThat(journal.records.getValue(TxnId(100)).state).isEqualTo(JournalState.REVERTED)
        val revert = journal.records.values.single { it.revertOf == TxnId(100) }
        assertThat(revert.state).isEqualTo(JournalState.COMMITTED)
        assertThat(revert.trigger).isEqualTo(RestoreEverything.TRIGGER)
        // Without the policy pause the run is not complete.
        assertThat(restore.lastResult.value?.complete).isFalse()
    }

    @Test
    fun `the watch start logs a missing pause once`() = runTest {
        val warnings = mutableListOf<String>()
        val start = EnforcementWatchStart(startWatchdog = {}, pauseBound = false, warn = { warnings += it })
        start.start(backgroundScope)
        start.start(backgroundScope)
        assertThat(warnings).containsExactly(EnforcementWatchStart.PAUSE_UNBOUND)
    }

    @Test
    fun `apply now is refused, unsupported or requested, never a fake success`() = runTest {
        val frozen = control(frozen = { true }, runsWithoutBridge = { false }).applyNow()
        assertThat((frozen as ControlResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)

        assertThat(control().applyNow()).isEqualTo(ControlResult.Unsupported)

        val reconciler = FakeReconciler()
        assertThat(control(reconciler = reconciler).applyNow()).isEqualTo(ControlResult.Done(readBack = null))
        assertThat(reconciler.runs).containsExactly(ReconcileReason.POLICY_CHANGED)

        reconciler.fail = true
        assertThat(control(reconciler = reconciler).applyNow()).isInstanceOf(ControlResult.Failed::class.java)
    }

    @Test
    fun `apply now with a lost bridge still runs while an action needs no bridge`() = runTest {
        val reconciler = FakeReconciler()

        val result = control(frozen = { true }, runsWithoutBridge = { true }, reconciler = reconciler).applyNow()

        assertThat(result).isEqualTo(ControlResult.Done(readBack = null))
        assertThat(reconciler.runs).containsExactly(ReconcileReason.POLICY_CHANGED)
        val failing = control(frozen = { true }, runsWithoutBridge = { error("no actions") }, reconciler = reconciler)
        assertThat(failing.applyNow()).isInstanceOf(ControlResult.Refused::class.java)
    }

    @Test
    fun `the watch starts once`() = runTest {
        var watchdogStarts = 0
        val start = EnforcementWatchStart(startWatchdog = { watchdogStarts++ })
        assertThat(start.start(backgroundScope)).isTrue()
        assertThat(start.start(backgroundScope)).isFalse()
        assertThat(watchdogStarts).isEqualTo(1)
    }

    @Test
    fun `a lost bridge does not refuse an action that declares no bridge capability`() = runTest {
        val h = WatchHarness(this)
        h.watchdog.start(backgroundScope)
        runCurrent()
        assertThat(h.watchdog.state.value).isInstanceOf(BridgeLinkState.Degraded::class.java)

        assertThat(h.executePlain("01")).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(h.plain.value).isEqualTo("01")
        // The bridge action stays refused at the same time.
        assertThat(h.execute("01")).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(h.action.value).isEqualTo("00")
    }

    private class WatchHarness(scope: TestScope) {
        val journal = MemoryJournal()
        // The setting needs the bridge's guarded modem writer.
        val action = FakeAction(value = "00", requires = setOf(CapabilityId("ctl.nv.write")))

        // A setting that the root helper changes: no bridge capability.
        val plain = FakeAction(value = "00", id = PLAIN_ACTION_ID, featureId = PLAIN_FEATURE_ID)
        val clock = TestClock(scope)
        val health = MutableStateFlow(BridgeHealth(BridgeState.UNKNOWN))
        val stats = MutableStateFlow(0L)
        var restarts = 0
        private val log = AndroidEnforcementLog()
        // The production pairing: no periodic alive signal and the default watchdog limits.
        private val link = ClientBridgeLink(health, stats, restart = { restarts++ })

        // The resolver settles open records with a runtime of its own; the plan runtime has the
        // bridge link check.
        private val resolver = JournalStartupResolver(journal, runtime(emptySet()), setOf(action), log)
        val watchdog = BridgeWatchdog(Optional.of(link), Provider { resolver }, Optional.empty(), clock, log)
        private val planRuntime = runtime(setOf(BridgeLinkCheck(watchdog) { setOf(action, plain) }))

        private fun runtime(checks: Set<PreflightCheck>) = EnforcementRuntime(
            journal = journal,
            checks = checks,
            bus = SilentBus(),
            clock = clock,
            log = log,
        )

        suspend fun execute(value: String): TransactionOutcome = planRuntime.execute(
            EnforcementRequest(action, DesiredState(TARGET, value, "policy"), "policy"),
        )

        suspend fun executePlain(value: String): TransactionOutcome = planRuntime.execute(
            EnforcementRequest(plain, DesiredState(Target(PLAIN_FEATURE_ID, SimSlot(0)), value, "policy"), "policy"),
        )
    }

    private class TestClock(private val scope: TestScope) : Clock {
        override fun elapsedNs(): Long = scope.testScheduler.currentTime * 1_000_000L

        override fun wallMs(): Long = BASE_WALL_MS + scope.testScheduler.currentTime
    }

    private class FakeReconciler : ReconcilerApi {
        val runs = ArrayList<ReconcileReason>()
        var fail = false

        override fun requestRun(reason: ReconcileReason) {
            if (fail) throw IllegalStateException("synthetic reconcile failure")
            runs += reason
        }

        override fun drift(): Flow<DriftReport> = emptyFlow()
    }

    /** A bus that takes every event and has no subscribers. */
    private class SilentBus : EventBus {
        override suspend fun publish(events: List<NormalizedEvent>) = Unit

        override fun tryPublish(event: NormalizedEvent): Boolean = true

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = emptyFlow()

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    /** A setting with one hex value. Apply and revert change it; observe and verify read it. */
    private class FakeAction(
        var value: String?,
        id: String = ACTION_ID,
        override val featureId: String = FEATURE_ID,
        requires: Set<CapabilityId> = emptySet(),
    ) : ActionPlugin {
        override val meta = PluginMeta(id, 1, 1..1, requires, emptySet())
        override val signallingCost: Boolean = false

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

        override suspend fun observe(target: Target): ActualState = ActualState(target, value)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
            PlanOutcome.of(desired, actual, MECHANISM)

        override suspend fun preflight(plan: Plan): PreflightResult = PreflightResult.Ready

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
            value = plan.newValue
            return ApplyResult.Applied(readBack = null)
        }

        override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, ActualState(plan.target, value))

        override suspend fun revert(record: JournalRecord): RevertResult {
            value = record.prevValue
            return RevertResult.Reverted(readBack = null)
        }
    }

    /** An in-memory journal. [unresolvedCalls] counts the passes of the start-up resolution. */
    private class MemoryJournal : JournalStore {
        val records = LinkedHashMap<TxnId, JournalRecord>()
        var unresolvedCalls = 0

        override suspend fun begin(record: JournalRecord): Boolean {
            if (records.containsKey(record.txnId)) return false
            records[record.txnId] = record
            return true
        }

        override suspend fun transition(
            txn: TxnId,
            state: JournalState,
            atMs: Long,
            readback: String?,
            abortReason: String?,
        ): Boolean {
            val record = records[txn] ?: return false
            records[txn] = record.copy(
                state = state,
                readback = readback ?: record.readback,
                abortReason = abortReason ?: record.abortReason,
                committedMs = if (state == JournalState.COMMITTED) atMs else record.committedMs,
                revertedMs = if (state == JournalState.REVERTED) atMs else record.revertedMs,
            )
            return true
        }

        override suspend fun get(txn: TxnId): JournalRecord? = records[txn]

        override suspend fun unresolved(): List<JournalRecord> {
            unresolvedCalls++
            return records.values.filter { it.state == JournalState.BEGUN }
        }

        override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> =
            records.values
                .filter { before == null || it.txnId.value < before.value }
                .sortedByDescending { it.txnId.value }
                .take(limit)

        override fun observe(limit: Int): Flow<List<JournalRecord>> = flowOf(records.values.toList())
    }

    private companion object {
        const val FEATURE_ID = "test_feature"
        const val ACTION_ID = "test_action"
        const val PLAIN_FEATURE_ID = "plain_feature"
        const val PLAIN_ACTION_ID = "plain_action"
        const val MECHANISM = "test_mechanism"
        const val BASE_WALL_MS = 1_700_000_000_000L
        val TARGET = Target(FEATURE_ID, SimSlot(0))

        fun committed(txn: TxnId) = JournalRecord(
            txnId = txn,
            featureId = FEATURE_ID,
            actionId = ACTION_ID,
            mechanism = MECHANISM,
            target = "test_target",
            sim = SimSlot(0),
            prevValue = "00",
            newValue = "01",
            state = JournalState.COMMITTED,
            trigger = "policy",
            begunMs = BASE_WALL_MS - 1_000,
            committedMs = BASE_WALL_MS - 900,
        )

        fun control(
            restore: () -> Flow<RestoreProgress> = { emptyFlow() },
            frozen: () -> Boolean = { false },
            runsWithoutBridge: () -> Boolean = { true },
            reconciler: ReconcilerApi? = null,
        ) = AppEnforcementControl(restore, frozen, runsWithoutBridge, reconciler)
    }
}
