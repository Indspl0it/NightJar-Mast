package dev.nightjar.mast.ui.health.state.modemdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.control.BridgeState
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModemDownHealthStateTest {

    // The banner rule takes the monitoring word as input; each case gives it as a fixed value. The app
    // tests feed this rule with the real monitoring rule of the health feed.
    private fun health(monitoring: MonitoringState, bridge: SourceState, modem: SourceState) =
        HealthStatus(monitoring = monitoring, bridge = bridge, modemData = modem, updatedMs = 0L)

    private val stopped = health(MonitoringState.BLIND, SourceState.OFF, SourceState.OFF)

    private fun TestScope.actions(bridge: BridgeControl?) =
        ModemDownActions(bridge, null, CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler)))

    @Test
    fun aBridgeThatIsStillConnectingShowsNoBanner() {
        // A connecting bridge (off) reads as starting: no "Not monitored" flash.
        val connecting = health(MonitoringState.STARTING, SourceState.OFF, SourceState.OFF)
        assertThat(ModemDownHealthRules.view(connecting, ModemTableState.MATCHED)).isNull()
    }

    @Test
    fun aDownBridgeOrModemSourceWithNothingElseLiveReadsNotWatching() {
        assertThat(ModemDownHealthRules.view(stopped, ModemTableState.MATCHED)).isEqualTo(ModemDownView.NotWatching)
        val modemOff = health(MonitoringState.BLIND, SourceState.LIVE, SourceState.OFF)
        assertThat(ModemDownHealthRules.view(modemOff, ModemTableState.UNKNOWN)).isEqualTo(ModemDownView.NotWatching)
    }

    @Test
    fun aStoppedBridgeWhileOtherPartsRunReadsLimitedWithTheRestartAction() {
        val limited = health(MonitoringState.DEGRADED, SourceState.OFF, SourceState.OFF)
        assertThat(ModemDownHealthRules.view(limited, ModemTableState.MATCHED)).isEqualTo(ModemDownView.LinkStopped)
    }

    @Test
    fun aPartThatThisPhoneDoesNotHaveIsALimitNotNotWatching() {
        // No DIAG on this phone: the modem data row says "not available"; no banner.
        val noDiag = health(MonitoringState.LIVE, SourceState.LIVE, SourceState.NOT_AVAILABLE)
        assertThat(ModemDownHealthRules.view(noDiag, ModemTableState.UNKNOWN)).isNull()
        // No root: the no-root banner covers it, with or without other live parts.
        val noRoot = health(MonitoringState.DEGRADED, SourceState.NOT_AVAILABLE, SourceState.NOT_AVAILABLE)
        assertThat(ModemDownHealthRules.view(noRoot, ModemTableState.UNKNOWN)).isNull()
        // A table mismatch still shows on a phone without DIAG.
        assertThat(ModemDownHealthRules.view(noDiag, ModemTableState.MISMATCHED))
            .isEqualTo(ModemDownView.TableMismatch(canExtract = false))
    }

    @Test
    fun aDegradedSourceStillWatches() {
        val degraded = health(MonitoringState.DEGRADED, SourceState.DEGRADED, SourceState.DEGRADED)
        assertThat(ModemDownHealthRules.view(degraded, ModemTableState.MATCHED)).isNull()
        assertThat(ModemDownHealthRules.view(null, ModemTableState.UNKNOWN)).isNull()
    }

    @Test
    fun aTableMismatchOffersExtractionOnlyWhenAllowed() {
        val live = health(MonitoringState.LIVE, SourceState.LIVE, SourceState.LIVE)
        assertThat(ModemDownHealthRules.view(live, ModemTableState.MISMATCHED))
            .isEqualTo(ModemDownView.TableMismatch(canExtract = false))
        assertThat(ModemDownHealthRules.view(live, ModemTableState.EXTRACTABLE))
            .isEqualTo(ModemDownView.TableMismatch(canExtract = true))
    }

    @Test
    fun aStoppedBridgeIsNotABannerBecauseTheProblemsBlockShowsIt() = runTest {
        val bridge = RecordingBridge()
        val provider = ModemDownHealthBannerProvider(TestFeed(stopped), actions(bridge), null)
        assertThat(provider.visible.first()).isFalse()
        provider.restart()
        assertThat(bridge.calls).containsExactly("restart")
    }

    @Test
    fun theBannerStaysForADecodingTableThatDoesNotMatch() = runTest {
        val live = health(MonitoringState.LIVE, SourceState.LIVE, SourceState.LIVE)
        val tables = object : ModemTableSource {
            override val table: Flow<ModemTableState> = flowOf(ModemTableState.EXTRACTABLE)
            override suspend fun extractFromModem() = Unit
        }
        val provider = ModemDownHealthBannerProvider(TestFeed(live), actions(null), tables)
        assertThat(provider.visible.first()).isTrue()
    }

    @Test
    fun aFailingRestartFreesTheHolderAndKeepsTheBridgeCall() = runTest {
        val bridge = RecordingBridge(fail = true)
        val actions = actions(bridge)
        actions.restartJob()?.join()
        assertThat(bridge.calls).containsExactly("restart")
        assertThat(actions.busy.value).isFalse()
    }

    @Test
    fun aModemRestartRunsThroughTheRestartActionsAndKeepsItsOutcome() = runTest {
        val restarts = RecordingRestarts(RestartOutcome.CALL_ACTIVE)
        val processScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val actions = ModemDownActions(null, null, processScope, restarts)

        assertThat(actions.canRestartModem).isTrue()
        assertThat(actions.lastModemRestart.value).isNull()
        actions.restartModemJob()?.join()

        assertThat(restarts.modemCalls).isEqualTo(1)
        assertThat(actions.lastModemRestart.value).isEqualTo(RestartOutcome.CALL_ACTIVE)
        assertThat(actions.busy.value).isFalse()
        processScope.cancel()
    }

    @Test
    fun aModemRestartAndABridgeRestartNeverRunTogether() = runTest {
        val gate = CompletableDeferred<Unit>()
        val bridge = RecordingBridge(gate = gate)
        val restarts = RecordingRestarts(RestartOutcome.DONE)
        val processScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val actions = ModemDownActions(bridge, null, processScope, restarts)

        assertThat(actions.restartJob()).isNotNull()
        assertThat(actions.restartModemJob()).isNull()
        gate.complete(Unit)
        runCurrent()
        assertThat(restarts.modemCalls).isEqualTo(0)
        processScope.cancel()
    }

    @Test
    fun withoutRestartActionsTheModemRestartDoesNothing() = runTest {
        val actions = actions(null)
        assertThat(actions.canRestartModem).isFalse()
        assertThat(actions.restartModemJob()).isNull()
    }

    @Test
    fun leavingTheScreenDoesNotCancelARunningRestart() = runTest {
        val gate = CompletableDeferred<Unit>()
        val bridge = RecordingBridge(gate = gate)
        val processScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val actions = ModemDownActions(bridge, null, processScope)

        // The screen taps "Restart monitoring", then the user leaves: the screen scope ends.
        val screen = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        screen.launch { actions.restart() }
        assertThat(actions.busy.value).isTrue()
        screen.cancel()

        gate.complete(Unit)
        runCurrent()
        assertThat(bridge.calls).containsExactly("restart")
        assertThat(bridge.finished).isTrue()
        assertThat(actions.busy.value).isFalse()
        processScope.cancel()
    }

    @Test
    fun aSecondTapWhileAnActionRunsDoesNothingAndANewBannerSeesItBusy() = runTest {
        val gate = CompletableDeferred<Unit>()
        val bridge = RecordingBridge(gate = gate)
        val processScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val actions = ModemDownActions(bridge, null, processScope)

        assertThat(actions.restartJob()).isNotNull()
        assertThat(actions.restartJob()).isNull()
        // The banner made on the next visit shares the holder and its busy state.
        val again = ModemDownHealthBannerProvider(TestFeed(stopped), actions, null)
        assertThat(again.visible.first()).isFalse()
        assertThat(actions.busy.value).isTrue()

        gate.complete(Unit)
        runCurrent()
        assertThat(bridge.calls).containsExactly("restart")
        assertThat(actions.busy.value).isFalse()
        processScope.cancel()
    }

    @Test
    fun aFailedActionFreesTheHolderForTheNextTap() = runTest {
        val bridge = RecordingBridge(fail = true)
        val processScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val actions = ModemDownActions(bridge, null, processScope)

        actions.restartJob()?.join()
        assertThat(actions.busy.value).isFalse()
        actions.restartJob()?.join()
        assertThat(bridge.calls).containsExactly("restart", "restart")
        processScope.cancel()
    }

    @Test
    fun withoutSourcesTheActionsDoNothing() = runTest {
        val actions = ModemDownActions(null, null, CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler)))

        assertThat(actions.canRestart).isFalse()
        assertThat(actions.canExtract).isFalse()
        assertThat(actions.restartJob()).isNull()
        assertThat(actions.extractJob()).isNull()
        assertThat(actions.busy.value).isFalse()
    }

    @Test
    fun noSourcesHideTheBanner() = runTest {
        assertThat(ModemDownHealthBannerProvider(null, actions(null), null).visible.first()).isFalse()
    }

    private class RecordingRestarts(private val outcome: RestartOutcome) : RestartActions {
        var modemCalls = 0
        override suspend fun restartModem(): RestartOutcome {
            modemCalls += 1
            return outcome
        }
        override suspend fun restartPhoneProcess(): RestartOutcome = error("The screen never restarts the phone process.")
    }

    private class TestFeed(private val status: HealthStatus) : HealthFeed {
        override fun health(): Flow<HealthStatus> = flowOf(status)
        override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> = emptyFlow()
    }

    private class RecordingBridge(
        private val fail: Boolean = false,
        private val gate: CompletableDeferred<Unit>? = null,
    ) : BridgeControl {
        val calls = mutableListOf<String>()
        var finished = false
        override val state: StateFlow<BridgeState> = MutableStateFlow(BridgeState.FAILED)
        override suspend fun start() {
            calls += "start"
        }
        override suspend fun stop() {
            calls += "stop"
        }
        override suspend fun restart() {
            calls += "restart"
            gate?.await()
            if (fail) error("bridge did not start")
            finished = true
        }
    }
}
