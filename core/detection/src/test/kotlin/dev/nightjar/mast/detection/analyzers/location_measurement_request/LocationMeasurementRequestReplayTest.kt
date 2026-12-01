package dev.nightjar.mast.detection.analyzers.location_measurement_request

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.fixtures.FixtureValue
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import org.junit.Test

/** Replay tests of the location measurement request analyzer on its fixtures. */
class LocationMeasurementRequestReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "imdt_no_location",
            "location_after_security",
            "logged_mdt_pre_security",
            "other_kinds",
            "pre_security_gated",
        )
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `measurement settings without the location flag make nothing`() {
        assertThat(Replay.run("imdt_no_location")).isEmpty()
    }

    @Test
    fun `the location flag after security is normal operator data collection and makes nothing`() {
        assertThat(Replay.run("location_after_security")).isEmpty()
        assertThat(Replay.descriptor.signals.map { it.key }).containsExactly(
            "location_in_reports_pre_security",
            "logged_measurements_pre_security",
            "location_report_request_pre_security",
        )
    }

    @Test
    fun `a logged measurement setting before security makes a strong finding`() {
        val finding = Replay.run("logged_mdt_pre_security").single()
        assertThat(finding.reason).isEqualTo("logged_measurements_pre_security")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
    }

    @Test
    fun `every request before security is strong and none after security makes a finding`() {
        val findings = Replay.run("other_kinds")
        assertThat(findings.map { it.reason }).containsExactly(
            "location_report_request_pre_security",
            "location_in_reports_pre_security",
        )
        for (finding in findings) {
            assertWithMessage(finding.reason).that(finding.signalClass).isEqualTo(SignalClass.STRONG)
            assertWithMessage(finding.reason).that(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        }
    }

    @Test
    fun `the attach gate fires on a request in its window`() {
        val finding = Replay.run("pre_security_gated").single()
        assertThat(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isTrue()
        assertThat(Replay.descriptor.gates).containsExactly(GateId.ATTACH_WINDOW)
    }

    @Test
    fun `the analyzer is quiet during an emergency call`() {
        assertThat(Replay.descriptor.quietDuringEmergencyCall).isTrue()
        val fixture = Replay.fixture("pre_security_gated")
        val inCall = fixture.copy(
            events = fixture.events.copy(
                context = fixture.events.context.orEmpty() + ("in_emergency" to FixtureValue.Bool(true)),
            ),
        )
        assertThat(Replay.run(inCall)).isEmpty()
    }

    @Test
    fun `a missing required capability blocks the analyzer and each tier state has its reason text`() {
        val descriptor = Replay.descriptor
        val required = descriptor.requires.all
        assertThat(required).isNotEmpty()

        val active = ActivationPlanner.evaluate(listOf(Replay.compiled), Replay.inputs(required))
        assertThat(active.activeIds).containsExactly(descriptor.id)

        for (missing in required) {
            for (status in listOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.NEEDS_INSTALL, AvailabilityStatus.UNVERIFIED)) {
                val inputs = Replay.inputs(required - missing, setOf(missing), status)
                val report = ActivationPlanner.evaluate(listOf(Replay.compiled), inputs)
                assertWithMessage("$missing $status").that(report.activeIds).isEmpty()
                assertThat(report.of(descriptor.id)?.blockers?.map { it.reason to it.subject })
                    .contains(BlockReason.CAPABILITY_UNAVAILABLE to missing.value)
            }
        }

        // T1 and T3 wait for research, T2 is full, T4 and T5 have no modem log.
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3)
        assertThat(descriptor.unavailable.map { it.state })
            .containsExactly(UnavailableState.UNAVAILABLE, UnavailableState.NEEDS_INSTALL, UnavailableState.UNVERIFIED)
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("location_measurement_request_unavailable_")
            assertWithMessage(name).that(Replay.stringNames).contains(name)
        }
    }
}
