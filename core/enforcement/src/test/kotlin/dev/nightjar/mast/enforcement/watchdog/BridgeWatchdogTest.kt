package dev.nightjar.mast.enforcement.watchdog

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.journal.JournalStartupResolver
import dev.nightjar.mast.enforcement.journal.ResolutionReport
import dev.nightjar.mast.enforcement.journal.ResolverConfig
import dev.nightjar.mast.enforcement.runtime.ActionFacts
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.PreflightContext
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BridgeWatchdogTest {
    private val link = FakeLink()
    private val reconciler = FakeReconciler()
    private val log = FakeLog()
    private val rig = Rig()
    private var resolves = 0

    @Test
    fun `before the first connection enforcement is frozen`() = runTest {
        val watchdog = watchdog()

        val state = watchdog.state.value as BridgeLinkState.Degraded

        assertThat(state.reason).isEqualTo(BridgeWatchdog.NOT_CONNECTED)
        assertThat(watchdog.frozen).isTrue()
    }

    @Test
    fun `a connection unfreezes, resolves the journal and asks for a reconcile run`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)

        link.send(BridgeLinkEvent.Connected)
        runCurrent()

        assertThat(watchdog.state.value).isInstanceOf(BridgeLinkState.Connected::class.java)
        assertThat(resolves).isEqualTo(1)
        assertThat(reconciler.reasons).containsExactly(ReconcileReason.CAPABILITY_CHANGED)
    }

    @Test
    fun `a quiet connected bridge stays connected because the link has no check-in`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()

        advanceTimeBy(3_600_000L)
        runCurrent()

        assertThat(watchdog.state.value).isInstanceOf(BridgeLinkState.Connected::class.java)
        assertThat(watchdog.frozen).isFalse()
    }

    @Test
    fun `a closed socket freezes enforcement and asks for one restart at once`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        link.restarts.clear()

        link.send(BridgeLinkEvent.Lost(BridgeWatchdog.SOCKET_CLOSED))
        runCurrent()
        val lost = watchdog.state.value as BridgeLinkState.Degraded
        assertThat(lost.reason).isEqualTo(BridgeWatchdog.SOCKET_CLOSED)
        assertThat(link.restarts).containsExactly(0L)

        // No timer asks again, however long the bridge stays away.
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(link.restarts).hasSize(1)
        assertThat((watchdog.state.value as BridgeLinkState.Degraded).nextRestartInMs).isNull()
    }

    @Test
    fun `a restart trigger while the bridge is lost asks for one more restart`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        link.send(BridgeLinkEvent.Lost(BridgeWatchdog.SOCKET_CLOSED))
        runCurrent()
        link.restarts.clear()

        link.triggers.emit(Unit)
        runCurrent()

        assertThat(link.restarts).hasSize(1)
        assertThat((watchdog.state.value as BridgeLinkState.Degraded).restarts).isEqualTo(2)
    }

    @Test
    fun `a restart trigger while the bridge is connected does nothing`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        link.restarts.clear()

        link.triggers.emit(Unit)
        runCurrent()

        assertThat(link.restarts).isEmpty()
    }

    @Test
    fun `when the bridge returns no restart follows and the journal is resolved again`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        link.send(BridgeLinkEvent.Lost("connect_failed"))
        runCurrent()

        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        val restartsBefore = link.restarts.size
        repeat(2) {
            advanceTimeBy(5_000L)
            link.send(BridgeLinkEvent.Alive)
            runCurrent()
        }

        assertThat(watchdog.state.value).isInstanceOf(BridgeLinkState.Connected::class.java)
        assertThat(link.restarts).hasSize(restartsBefore)
        assertThat(resolves).isEqualTo(2)
    }

    @Test
    fun `without a bridge link enforcement stays frozen`() = runTest {
        val watchdog = BridgeWatchdog(null, { null }, reconciler, rig.clock, log)
        watchdog.start(backgroundScope)
        runCurrent()

        assertThat((watchdog.state.value as BridgeLinkState.Degraded).reason).isEqualTo(BridgeWatchdog.NO_LINK)
    }

    @Test
    fun `a link flow that ends counts as lost`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()

        link.close()
        runCurrent()

        assertThat((watchdog.state.value as BridgeLinkState.Degraded).reason).isEqualTo(BridgeWatchdog.LINK_ENDED)
    }

    @Test
    fun `the bridge check refuses plans of bridge actions only while the bridge is lost`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        val check = BridgeLinkCheck({ true }, { watchdog.state.value })
        val context = rigContext()

        assertThat(check.check(context)).isInstanceOf(PreflightResult.Refused::class.java)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        assertThat(check.check(context)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `with no bridge an action that does not need it still applies`() = runTest {
        val watchdog = BridgeWatchdog(null, { null }, reconciler, rig.clock, log)
        watchdog.start(backgroundScope)
        runCurrent()
        // A network-type toggle through the root helper declares no bridge capability.
        val toggle = FakeAction(FakeDevice(), featureId = "block_2g", id = "network_type_block")
        val writerFake = FakeAction(FakeDevice(), featureId = "nv", id = "nv_hardening")
        val writer = Declared(writerFake, "ctl.nv.write")
        val check = BridgeLinkCheck(watchdog) { setOf(toggle, writer) }
        val guarded = Rig(checks = setOf(check))

        val applied = guarded.runtime.execute(toggle.request())
        val refused = guarded.runtime.execute(EnforcementRequest(writer, writerFake.desired(), "policy"))

        assertThat(applied).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(toggle.device.value).isEqualTo(Values.NEW)
        assertThat(refused).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat((refused as TransactionOutcome.Aborted).reason).contains(BridgeLinkCheck.NAME)
        assertThat(writerFake.calls).doesNotContain("apply")
        assertThat(writerFake.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `the bridge check reads the declared capabilities of the bound actions`() = runTest {
        val watchdog = watchdog()
        watchdog.start(backgroundScope)
        runCurrent()
        val plain = FakeAction(FakeDevice(), id = "plain_action")
        val efs = Declared(FakeAction(FakeDevice(), id = "efs_action"), "obs.efs.read")
        val check = BridgeLinkCheck(watchdog) { setOf(plain, efs) }

        assertThat(check.check(contextOf(plain))).isEqualTo(PreflightResult.Ready)
        assertThat(check.check(contextOf(efs))).isInstanceOf(PreflightResult.Refused::class.java)
        // An action ID that no bound action has does not need the bridge.
        assertThat(check.check(contextOf(FakeAction(FakeDevice(), id = "unbound_action")))).isEqualTo(PreflightResult.Ready)

        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        assertThat(check.check(contextOf(efs))).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `only the bridge capabilities count as needing the bridge`() {
        assertThat(BridgeLinkCheck.needsBridge(setOf(CapabilityId("ctl.net_type.disable_2g")))).isFalse()
        assertThat(BridgeLinkCheck.needsBridge(setOf(CapabilityId("ctl.ss.forwarding_set")))).isFalse()
        assertThat(BridgeLinkCheck.needsBridge(emptySet())).isFalse()
        assertThat(BridgeLinkCheck.needsBridge(setOf(CapabilityId("ctl.pdc.select"), CapabilityId("ctl.modem.restart"))))
            .isTrue()
    }

    @Test
    fun `a killed bridge freezes plans, keeps committed changes, and resolves open records on return`() = runTest {
        lateinit var watchdog: BridgeWatchdog
        val guarded = Rig(checks = setOf(BridgeLinkCheck({ true }, { watchdog.state.value })))
        val action = FakeAction(FakeDevice())
        val other = FakeAction(FakeDevice(Values.NEW), featureId = "block_3g", id = "block_3g_action")
        val resolver = JournalStartupResolver(
            guarded.journal,
            guarded.runtime,
            setOf(action, other),
            log,
            ResolverConfig(maxPerPass = 16),
        )
        watchdog = BridgeWatchdog(
            link,
            { resolver.resolveOnce() },
            reconciler,
            guarded.clock,
            log,
        )
        watchdog.start(backgroundScope)
        link.send(BridgeLinkEvent.Connected)
        runCurrent()
        val committed = (guarded.runtime.execute(action.request()) as TransactionOutcome.Committed).txn
        // An open record, as a change left it when the bridge died during its write.
        guarded.journal.begin(openRecord(other))

        link.send(BridgeLinkEvent.Lost(BridgeWatchdog.SOCKET_CLOSED))
        runCurrent()
        val refused = guarded.runtime.execute(action.request(Values.OTHER))

        assertThat(refused).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat((refused as TransactionOutcome.Aborted).reason).contains(BridgeLinkCheck.NAME)
        assertThat(action.device.value).isEqualTo(Values.NEW)
        assertThat(guarded.journal.get(committed)?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(action.calls.count { it == "revert" }).isEqualTo(0)
        assertThat(guarded.journal.get(TxnId(OPEN_TXN))?.state).isEqualTo(JournalState.BEGUN)

        link.send(BridgeLinkEvent.Connected)
        runCurrent()

        assertThat(guarded.journal.get(TxnId(OPEN_TXN))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(guarded.journal.unresolved().filter { it.state == JournalState.BEGUN }).isEmpty()
        assertThat(reconciler.reasons).hasSize(2)
    }

    private fun watchdog(): BridgeWatchdog = BridgeWatchdog(
        link,
        {
            resolves += 1
            ResolutionReport(0, 0, 0, 0, emptyList(), readFailed = false, skipped = 0)
        },
        reconciler,
        rig.clock,
        log,
    )

    private fun contextOf(action: ActionPlugin): PreflightContext = rigContext().copy(action = ActionFacts.of(action))

    /** [fake] with the declared capabilities [requires]. */
    private class Declared(fake: FakeAction, vararg requires: String) : ActionPlugin by fake {
        override val meta: PluginMeta = fake.meta.copy(requires = requires.mapTo(LinkedHashSet()) { CapabilityId(it) })
    }

    private fun rigContext(): PreflightContext = PreflightContext(
        action = ActionFacts.of(FakeAction(FakeDevice())),
        plan = Plan(
            target = FakeAction(FakeDevice()).target(),
            previousValue = Values.PREV,
            previousAbsent = false,
            newValue = Values.NEW,
            mechanism = FakeAction.MECHANISM,
        ),
        txn = TxnId(5),
        trigger = "policy",
    )

    private fun openRecord(action: FakeAction): JournalRecord = JournalRecord(
        txnId = TxnId(OPEN_TXN),
        featureId = action.featureId,
        actionId = action.meta.id,
        mechanism = FakeAction.MECHANISM,
        target = "${action.featureId}/sim0",
        sim = SimSlot(0),
        prevValue = Values.PREV,
        newValue = Values.NEW,
        state = JournalState.BEGUN,
        trigger = "policy",
        begunMs = 1L,
    )

    /** A link whose events a test sends. [restarts] holds the virtual time of each restart request. */
    private inner class FakeLink : BridgeLink {
        private val channel = Channel<BridgeLinkEvent>(Channel.UNLIMITED)
        val restarts = mutableListOf<Long>()

        override val events: Flow<BridgeLinkEvent> = channel.receiveAsFlow()

        val triggers = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 8)

        override val restartTriggers: Flow<Unit> = triggers

        override suspend fun requestRestart() {
            restarts += currentCoroutineContext()[TestCoroutineScheduler]?.currentTime ?: -1L
        }

        fun send(event: BridgeLinkEvent) {
            channel.trySend(event)
        }

        fun close() {
            channel.close()
        }
    }

    private class FakeReconciler : ReconcilerApi {
        val reasons = mutableListOf<ReconcileReason>()

        override fun requestRun(reason: ReconcileReason) {
            reasons += reason
        }

        override fun drift(): Flow<DriftReport> = emptyFlow()
    }

    private companion object {
        const val OPEN_TXN: Long = 4_242L
    }
}
