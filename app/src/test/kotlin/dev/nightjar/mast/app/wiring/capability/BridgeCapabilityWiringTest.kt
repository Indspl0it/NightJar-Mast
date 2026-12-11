package dev.nightjar.mast.app.wiring.capability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeConnection
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.DiagProbe
import dev.nightjar.mast.backend.bridgeclient.health.RootAccess
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BridgeCapabilityWiringTest {
    private val logMeta = CapabilityId("obs.meta.rrc_nas")

    private class CountingRoot(@Volatile var result: RootCheck) : RootAccess {
        @Volatile
        var checks: Int = 0
            private set

        override suspend fun check(): RootCheck {
            checks++
            return result
        }
    }

    private class UpConnection : BridgeConnection {
        private val state = MutableStateFlow(BridgeHealth.INITIAL)
        override val health: StateFlow<BridgeHealth> = state.asStateFlow()

        override fun start() {
            state.value = BridgeHealth(BridgeState.UP, sessionId = 1L)
        }

        override suspend fun stop() {
            state.value = BridgeHealth(BridgeState.STOPPED)
        }
    }

    private class Rig(val root: CountingRoot, val registry: CapabilityRegistry, val wiring: BridgeCapabilityWiring)

    private fun TestScope.rig(root: RootCheck): Rig {
        val rootAccess = CountingRoot(root)
        val registry = CapabilityRegistry()
        val monitor = BridgeHealthMonitor(rootAccess, UpConnection(), DiagProbe { null }, backgroundScope)
        val wiring = BridgeCapabilityWiring(
            monitor = monitor,
            overrides = BridgeHealthOverrides(registry),
            scope = backgroundScope,
        )
        return Rig(rootAccess, registry, wiring)
    }

    @Test
    fun `start applies the no-root state to the registry`() = runTest {
        val rig = rig(RootCheck.DENIED)
        rig.wiring.start()
        runCurrent()

        assertThat(rig.wiring.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)
        assertThat(rig.registry[logMeta]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(rig.registry[logMeta]?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_ROOT_REASON)
    }

    @Test
    fun `a second start does nothing`() = runTest {
        val rig = rig(RootCheck.DENIED)
        rig.wiring.start()
        rig.wiring.start()
        runCurrent()
        assertThat(rig.root.checks).isEqualTo(1)
    }

    @Test
    fun `foreground before start checks nothing`() = runTest {
        val rig = rig(RootCheck.DENIED)
        assertThat(rig.wiring.onForeground()).isFalse()
        runCurrent()
        assertThat(rig.root.checks).isEqualTo(0)
    }

    @Test
    fun `foreground checks root again only without root`() = runTest {
        val rig = rig(RootCheck.DENIED)
        rig.wiring.start()
        runCurrent()

        assertThat(rig.wiring.onForeground()).isTrue()
        runCurrent()
        assertThat(rig.root.checks).isEqualTo(2)

        // Each foreground checks again: no timer or interval holds the check back.
        assertThat(rig.wiring.onForeground()).isTrue()
        runCurrent()
        assertThat(rig.root.checks).isEqualTo(3)
    }

    @Test
    fun `root granted at a foreground clears the no-root marks`() = runTest {
        val rig = rig(RootCheck.DENIED)
        rig.wiring.start()
        runCurrent()

        rig.root.result = RootCheck.GRANTED
        assertThat(rig.wiring.onForeground()).isTrue()
        runCurrent()

        assertThat(rig.wiring.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(rig.registry.inputs.runtime).isEmpty()
        // With root the foreground does not check again.
        assertThat(rig.wiring.onForeground()).isFalse()
        assertThat(rig.root.checks).isEqualTo(2)
    }
}
