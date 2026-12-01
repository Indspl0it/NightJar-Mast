package dev.nightjar.mast.app.wiring.onboarding

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.lang.reflect.Proxy

class DeviceCheckRequestRootTest {

    private class Rig(result: RootCheck) {
        var checks = 0
        var opened = 0
        val source = AppDeviceCheckSource(
            bridge = flowOf(BridgeAvailability.INITIAL),
            registry = registryStub(),
            hookState = flowOf(null),
            features = { emptyList() },
            recheckRoot = {
                checks++
                BridgeAvailability.INITIAL.copy(rootCheck = result)
            },
            openRootManager = {
                opened++
                true
            },
        )

        companion object {
            /** The root buttons never read the registry. */
            fun registryStub(): CapabilityRegistry = Proxy.newProxyInstance(
                CapabilityRegistry::class.java.classLoader,
                arrayOf(CapabilityRegistry::class.java),
            ) { _, _, _ -> error("The registry is not used here.") } as CapabilityRegistry
        }
    }

    @Test
    fun requestRootOpensTheRootManagerWhenTheCheckIsStillDenied() = runTest {
        val rig = Rig(RootCheck.DENIED)
        rig.source.requestRoot()
        assertThat(rig.checks).isEqualTo(1)
        assertThat(rig.opened).isEqualTo(1)
    }

    @Test
    fun requestRootOpensNothingOnceRootIsGranted() = runTest {
        val rig = Rig(RootCheck.GRANTED)
        rig.source.requestRoot()
        assertThat(rig.checks).isEqualTo(1)
        assertThat(rig.opened).isEqualTo(0)
    }

    @Test
    fun requestRootOpensNothingWithoutSu() = runTest {
        val rig = Rig(RootCheck.ABSENT)
        rig.source.requestRoot()
        assertThat(rig.opened).isEqualTo(0)
    }

    @Test
    fun tryAgainOnlyRunsTheCheck() = runTest {
        val rig = Rig(RootCheck.DENIED)
        rig.source.rerun()
        assertThat(rig.checks).isEqualTo(1)
        assertThat(rig.opened).isEqualTo(0)
    }
}
