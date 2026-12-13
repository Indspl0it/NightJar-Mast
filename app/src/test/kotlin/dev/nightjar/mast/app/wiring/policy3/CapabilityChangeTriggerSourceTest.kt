package dev.nightjar.mast.app.wiring.policy3

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class CapabilityChangeTriggerSourceTest {
    @Test
    fun `the state at start asks for nothing and each change asks for one capability pass`() = runTest {
        val state = MutableStateFlow<Any>(setOf<String>() to emptyMap<String, String>())
        val source = CapabilityChangeTriggerSource(state)

        source.triggers().test {
            expectNoEvents()
            // The probe ends: the install level is known now.
            state.value = setOf("L1", "L2") to emptyMap<String, String>()
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.CAPABILITY_CHANGED)
            // An equal value is no change.
            state.value = setOf("L1", "L2") to emptyMap<String, String>()
            expectNoEvents()
            state.value = setOf("L1", "L2") to mapOf("ctl.gps_conf.overlay" to "available")
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.CAPABILITY_CHANGED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a changed capability that no skipped or held feature waits for asks for no pass`() = runTest {
        val levels = setOf("L1", "L2", "L3")
        val state = MutableStateFlow<Any>(
            CapabilityChangeTriggerSource.contentOf(levels, mapOf("obs.sim.files" to "unavailable", "ctl.location.lpp" to "unavailable")),
        )
        var waited = setOf("ctl.location.lpp")
        val source = CapabilityChangeTriggerSource(state) { waited }

        source.triggers().test {
            // Before the fix each late probe result gave full passes on every SIM with nothing to do.
            state.value = CapabilityChangeTriggerSource.contentOf(levels, mapOf("obs.sim.files" to "available", "ctl.location.lpp" to "unavailable"))
            expectNoEvents()
            state.value = CapabilityChangeTriggerSource.contentOf(levels, mapOf("obs.sim.files" to "available", "ctl.location.lpp" to "available"))
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.CAPABILITY_CHANGED)
            // A change of the install levels always asks.
            waited = emptySet()
            state.value = CapabilityChangeTriggerSource.contentOf(setOf("L1"), mapOf("obs.sim.files" to "available", "ctl.location.lpp" to "available"))
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.CAPABILITY_CHANGED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a probe again with the same statuses asks for no pass`() = runTest {
        val id = dev.nightjar.mast.dal.api.capability.CapabilityId("ctl.gps_conf.overlay")
        fun probed(reason: String, confidence: dev.nightjar.mast.dal.api.capability.AvailabilityConfidence) =
            mapOf(
                id to dev.nightjar.mast.dal.api.capability.Availability(
                    dev.nightjar.mast.dal.api.capability.AvailabilityStatus.AVAILABLE,
                    reason,
                    null,
                    confidence,
                ),
            ).mapValues { (_, availability) -> availability.status }
        val levels = setOf("L1", "L2", "L3")
        val state = MutableStateFlow(
            CapabilityChangeTriggerSource.contentOf(levels, probed("first", dev.nightjar.mast.dal.api.capability.AvailabilityConfidence.PROBED)),
        )
        val source = CapabilityChangeTriggerSource(state)

        source.triggers().test {
            // Opening a screen probes the backends again: other reason texts, same statuses. Before the fix each probe
            // gave full passes on every SIM.
            state.value = CapabilityChangeTriggerSource.contentOf(
                levels,
                probed("second", dev.nightjar.mast.dal.api.capability.AvailabilityConfidence.DECLARED),
            )
            expectNoEvents()
            state.value = CapabilityChangeTriggerSource.contentOf(levels, mapOf(id to "unavailable"))
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.CAPABILITY_CHANGED)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
