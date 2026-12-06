package dev.nightjar.mast.detection.analyzers.vowifi_untrusted_wifi

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import org.junit.Test

/** Replay tests of the calls over unfamiliar Wi-Fi analyzer on its fixtures. */
class VowifiUntrustedWifiReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast("unfamiliar_wifi", "familiar_wifi", "not_on_wifi")
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `calls over an unfamiliar Wi-Fi network make one weak info row`() {
        val finding = Replay.run("unfamiliar_wifi").single()
        assertThat(finding.reason).isEqualTo("vowifi_untrusted")
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.DEVICE_INTEGRITY)
    }

    @Test
    fun `calls over a familiar Wi-Fi network store nothing`() {
        assertThat(Replay.run("familiar_wifi")).isEmpty()
    }

    @Test
    fun `cellular, unregistered and low confidence registrations store nothing`() {
        assertThat(Replay.run("not_on_wifi")).isEmpty()
    }

    @Test
    fun `a missing required capability blocks the analyzer and each state has its reason text`() {
        val descriptor = Replay.descriptor
        val required = descriptor.requires.all
        assertThat(required).isNotEmpty()

        val active = ActivationPlanner.evaluate(listOf(Replay.compiled), Replay.inputs(required))
        assertThat(active.activeIds).containsExactly(descriptor.id)

        for (missing in required) {
            for (status in listOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.NEEDS_PERMISSION)) {
                val inputs = Replay.inputs(required - missing, setOf(missing), status)
                val report = ActivationPlanner.evaluate(listOf(Replay.compiled), inputs)
                assertWithMessage("$missing $status").that(report.activeIds).isEmpty()
                assertThat(report.of(descriptor.id)?.blockers?.map { it.reason to it.subject })
                    .contains(BlockReason.CAPABILITY_UNAVAILABLE to missing.value)
            }
        }

        // The framework reports registration and Wi-Fi on every tier.
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5)
        assertThat(descriptor.unavailable.map { it.state })
            .containsExactly(UnavailableState.NEEDS_PERMISSION, UnavailableState.UNAVAILABLE)
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("vowifi_untrusted_wifi_unavailable_")
            assertWithMessage(name).that(Replay.stringNames).contains(name)
        }
    }
}
