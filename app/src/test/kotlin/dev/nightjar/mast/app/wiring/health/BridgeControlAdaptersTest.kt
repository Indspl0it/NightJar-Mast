package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.bridge.watchdog.WatchdogStatus
import dev.nightjar.mast.core.api.service.control.BridgeState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BridgeControlAdaptersTest {

    private fun availability(state: BridgeAvailabilityState, root: RootCheck? = RootCheck.GRANTED) =
        BridgeAvailability(state, rootCheck = root)

    @Test
    fun theStateFollowsTheBridgeAvailability() {
        val cases = mapOf(
            BridgeAvailabilityState.NO_ROOT to BridgeState.UNAVAILABLE,
            BridgeAvailabilityState.UP to BridgeState.RUNNING,
            BridgeAvailabilityState.NO_DIAG to BridgeState.RUNNING,
            BridgeAvailabilityState.DOWN to BridgeState.FAILED,
            BridgeAvailabilityState.REFUSED to BridgeState.FAILED,
            BridgeAvailabilityState.STOPPED to BridgeState.STOPPED,
            BridgeAvailabilityState.CONNECTING to BridgeState.STARTING,
            BridgeAvailabilityState.UNKNOWN to BridgeState.STARTING,
        )
        cases.forEach { (input, expected) ->
            assertThat(WatchdogBridgeControl.stateOf(availability(input), WatchdogStatus.Running(0))).isEqualTo(expected)
        }
    }

    @Test
    fun theActionsDriveTheWatchdogAndTheClient() = runTest {
        val calls = mutableListOf<String>()
        val source = MutableStateFlow(availability(BridgeAvailabilityState.DOWN))
        val control = WatchdogBridgeControl(
            availability = source,
            status = { null },
            startWatchdog = { calls += "watchdog start" },
            stopWatchdog = { calls += "watchdog stop" },
            manualRestart = { calls += "manual restart" },
            connect = { calls += "connect" },
            disconnect = { calls += "disconnect" },
            scope = backgroundScope,
        )
        assertThat(control.state.value).isEqualTo(BridgeState.FAILED)

        control.restart()
        control.stop()
        control.start()

        assertThat(calls).containsExactly(
            "manual restart", "connect", "watchdog stop", "disconnect", "watchdog start", "connect",
        ).inOrder()

        source.value = availability(BridgeAvailabilityState.UP)
        runCurrent()
        assertThat(control.state.first { it == BridgeState.RUNNING }).isEqualTo(BridgeState.RUNNING)
    }

    @Test
    fun rootIsMissingOnlyWhenDeniedOrAbsent() = runTest {
        val source = MutableStateFlow(availability(BridgeAvailabilityState.UNKNOWN, root = null))
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { BridgeRootSource(source).rootMissing.take(4).toList(seen) }
        runCurrent()
        source.value = availability(BridgeAvailabilityState.NO_ROOT, root = RootCheck.DENIED)
        runCurrent()
        source.value = availability(BridgeAvailabilityState.UP, root = RootCheck.GRANTED)
        runCurrent()
        source.value = availability(BridgeAvailabilityState.NO_ROOT, root = RootCheck.ABSENT)
        runCurrent()
        source.value = availability(BridgeAvailabilityState.UNKNOWN, root = RootCheck.UNKNOWN)
        runCurrent()

        assertThat(seen).containsExactly(false, true, false, true).inOrder()
    }
}
