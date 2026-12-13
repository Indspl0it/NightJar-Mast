package dev.nightjar.mast.app.wiring.bringup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.watchdog.BridgeStartGate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StartGateAwaitTest {

    @Test
    fun `the first connection waits for the check and goes on when the gate opens`() = runTest {
        val gate = BridgeStartGate()
        var checks = 0
        var connected = false
        launch {
            gate.awaitOpen { checks++ }
            connected = true
        }
        runCurrent()
        assertThat(checks).isEqualTo(1)
        assertThat(connected).isFalse()

        gate.open()
        runCurrent()
        assertThat(connected).isTrue()
    }

    @Test
    fun `an open gate asks for no check and does not wait`() = runTest {
        var checks = 0
        BridgeStartGate.opened().awaitOpen { checks++ }
        assertThat(checks).isEqualTo(0)
    }

    @Test
    fun `a cancelled wait leaves the gate and a later open still works`() = runTest {
        val gate = BridgeStartGate()
        val waiting = launch { gate.awaitOpen {} }
        runCurrent()
        waiting.cancel()
        runCurrent()

        gate.open()
        var later = false
        gate.awaitOpen { later = true }
        assertThat(later).isFalse()
        assertThat(gate.isOpen).isTrue()
    }
}
