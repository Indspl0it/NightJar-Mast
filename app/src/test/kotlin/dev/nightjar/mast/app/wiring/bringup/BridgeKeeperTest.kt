package dev.nightjar.mast.app.wiring.bringup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BridgeKeeperTest {

    private val availability = MutableStateFlow(BridgeAvailability.INITIAL)
    private val health = MutableStateFlow(BridgeHealth.INITIAL)
    private val watchdog = RecordingWatchdog()

    @Test
    fun nothingStartsUntilRootIsGranted() = runTest {
        keeper().start()
        runCurrent()
        availability.value = BridgeAvailability(BridgeAvailabilityState.NO_ROOT, rootCheck = RootCheck.DENIED)
        runCurrent()

        assertThat(watchdog.calls).isEmpty()

        availability.value = BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED)
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start")
    }

    @Test
    fun aSecondStartDoesNothing() = runTest {
        val keeper = keeper()
        assertThat(keeper.start()).isTrue()
        assertThat(keeper.start()).isFalse()
        grantRoot()

        assertThat(watchdog.calls.count { it == "start" }).isEqualTo(1)
    }

    @Test
    fun aSessionIsAConnectionAndItsEndIsAClosedSocket() = runTest {
        keeper().start()
        grantRoot()

        health.value = BridgeHealth(BridgeState.UP, sessionId = 1L)
        runCurrent()
        health.value = BridgeHealth(BridgeState.DOWN, reason = "eof")
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start", "connected", "closed").inOrder()
    }

    @Test
    fun aNewSessionWithoutADownStateClosesTheOldOneFirst() = runTest {
        keeper().start()
        grantRoot()

        health.value = BridgeHealth(BridgeState.UP, sessionId = 1L)
        runCurrent()
        health.value = BridgeHealth(BridgeState.UP, sessionId = 2L)
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start", "connected", "closed", "connected").inOrder()
    }

    @Test
    fun aDownStateWithoutASessionIsNotAClosedSocket() = runTest {
        keeper().start()
        grantRoot()

        health.value = BridgeHealth(BridgeState.CONNECTING)
        runCurrent()
        health.value = BridgeHealth(BridgeState.DOWN, reason = "refused")
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start")
    }

    @Test
    fun aHealthySessionMakesNoCallsAndRunsNoTimer() = runTest {
        keeper().start()
        grantRoot()
        health.value = BridgeHealth(BridgeState.UP, sessionId = 1L)
        runCurrent()

        advanceTimeBy(3_600_000L)
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start", "connected").inOrder()
        assertThat(reconnects).isEqualTo(0)
    }

    @Test
    fun aStoppedClientStopsTheTimersAndALaterSessionStartsThemAgain() = runTest {
        keeper().start()
        grantRoot()
        health.value = BridgeHealth(BridgeState.UP, sessionId = 1L)
        runCurrent()

        health.value = BridgeHealth(BridgeState.STOPPED, reason = "stopped")
        runCurrent()
        health.value = BridgeHealth(BridgeState.UP, sessionId = 2L)
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start", "connected", "stop", "start", "connected").inOrder()
    }

    private val wakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var reconnects = 0

    private fun TestScope.keeper() = BridgeKeeper(
        availability = availability,
        health = health,
        watchdog = watchdog,
        scope = backgroundScope,
        wakeups = wakeups,
        reconnectNow = { reconnects++ },
        triggers = triggers,
    )

    private val triggers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    @Test
    fun aWakeupWithTheSessionDownAsksForOneReconnectAndRunsNoTimer() = runTest {
        keeper().start()
        grantRoot()
        health.value = BridgeHealth(BridgeState.DOWN, reason = "socket_closed")
        runCurrent()
        assertThat(reconnects).isEqualTo(0)

        wakeups.tryEmit(Unit)
        runCurrent()
        assertThat(reconnects).isEqualTo(1)
        // No timer asks again, however long the session stays down.
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(reconnects).isEqualTo(1)

        health.value = BridgeHealth(BridgeState.UP, sessionId = 2L)
        runCurrent()
        assertThat(reconnects).isEqualTo(1)
    }

    @Test
    fun eachNewWakeupAsksForOneMoreReconnect() = runTest {
        keeper().start()
        grantRoot()
        health.value = BridgeHealth(BridgeState.DOWN, reason = "socket_closed")
        runCurrent()
        wakeups.tryEmit(Unit)
        runCurrent()
        assertThat(reconnects).isEqualTo(1)

        wakeups.tryEmit(Unit)
        runCurrent()
        assertThat(reconnects).isEqualTo(2)
    }

    @Test
    fun aWakeupWithTheSessionUpOrStoppedAsksForNoReconnect() = runTest {
        keeper().start()
        grantRoot()
        health.value = BridgeHealth(BridgeState.UP, sessionId = 1L)
        runCurrent()
        wakeups.tryEmit(Unit)
        runCurrent()
        health.value = BridgeHealth(BridgeState.STOPPED, reason = "stopped")
        runCurrent()
        wakeups.tryEmit(Unit)
        runCurrent()
        advanceTimeBy(60_000L)
        runCurrent()

        assertThat(reconnects).isEqualTo(0)
        assertThat(watchdog.calls).containsExactly("start", "connected", "stop").inOrder()
    }

    private fun TestScope.grantRoot() {
        availability.value = BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED)
        runCurrent()
    }

    @Test
    fun aWakeupReportsALiveSessionThatTheWatchdogCountsAsDownAsConnectedAgain() = runTest {
        keeper().start()
        grantRoot()
        health.value = BridgeHealth(BridgeState.UP, sessionId = 1L)
        runCurrent()
        watchdog.running = false

        wakeups.tryEmit(Unit)
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start", "connected", "connected").inOrder()
        assertThat(reconnects).isEqualTo(0)
    }

    private class RecordingWatchdog : WatchdogPort {
        val calls = mutableListOf<String>()
        var running = true

        override fun isRunning(): Boolean = running

        override fun start() {
            calls += "start"
        }

        override fun stop() {
            calls += "stop"
        }

        override fun onConnected() {
            calls += "connected"
        }

        override fun onSocketClosed() {
            calls += "closed"
        }

        override fun onTrigger() {
            calls += "trigger"
        }
    }

    @Test
    fun eachSystemEventGivesTheWatchdogOneStartRequestAndNoTimerRuns() = runTest {
        keeper().start()
        grantRoot()
        advanceTimeBy(24L * 3_600_000L)
        runCurrent()
        assertThat(watchdog.calls).containsExactly("start")

        triggers.tryEmit(Unit)
        runCurrent()

        assertThat(watchdog.calls).containsExactly("start", "trigger").inOrder()
    }
}
