package dev.nightjar.mast.detection.analyzers.auth_failure_burst.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.FixtureReplay
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import org.junit.Test

/** Replay tests of the authentication failure burst counter on its fixtures. */
class AuthFailureBurstReplayTest {
    private val replay = FixtureReplay("auth-failure-burst")

    @Test
    fun `every fixture replays to its expected findings`() {
        val names = replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "benign_resync",
            "failure_burst",
            "burst_in_attach_window",
            "plaintext_causes",
            "unknown_cause_counts",
            "two_failures_then_response",
            "slow_failures",
            "low_confidence",
            "reject",
            "reject_after_failure",
            "reject_in_attach_window",
        )
        for (name in names) {
            val fixture = replay.fixture(name)
            assertWithMessage(name).that(replay.run(fixture).map(replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `the 2G resync of the reference capture records only the Info record`() {
        val finding = replay.run("benign_resync").single()

        assertThat(finding.reason).isEqualTo("sync_failure_seen")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
    }

    @Test
    fun `four MAC failures in six minutes make one medium finding at the third failure`() {
        val fixture = replay.fixture("failure_burst")
        val finding = replay.run(fixture).single()
        val third = fixture.events.events.first { it.seq == 6L }

        assertThat(finding.reason).isEqualTo("auth_failure_burst")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.tsElapsedNs).isEqualTo(third.ts_elapsed_ns)
    }

    @Test
    fun `an authentication reject makes a medium finding at once`() {
        val fixture = replay.fixture("reject")
        val finding = replay.run(fixture).single()
        val reject = fixture.events.events.last()

        assertThat(finding.reason).isEqualTo("auth_reject")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCKED_OUT)
        assertThat(finding.tsElapsedNs).isEqualTo(reject.ts_elapsed_ns)
    }

    @Test
    fun `a reject in the attach window carries the fired attach gate`() {
        val finding = replay.run("reject_in_attach_window").single()

        assertThat(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isTrue()
    }

    @Test
    fun `a burst in the attach window carries the fired attach gate`() {
        val finding = replay.run("burst_in_attach_window").single()

        assertThat(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isTrue()
        assertThat(replay.descriptor.gates)
            .containsExactly(GateId.ATTACH_WINDOW, GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun `plaintext causes 20 21 and 26 all count`() {
        val fixture = replay.fixture("plaintext_causes")
        val causes = fixture.events.events.mapNotNull { it.nas_procedure_observed?.auth_failure_cause?.name }

        assertThat(causes).containsExactly(
            "AUTH_FAILURE_CAUSE_MAC_FAILURE",
            "AUTH_FAILURE_CAUSE_SYNCH_FAILURE",
            "AUTH_FAILURE_CAUSE_NON_EPS_UNACCEPTABLE",
        ).inOrder()
        assertThat(replay.run(fixture).single().reason).isEqualTo("auth_failure_burst")
    }

    @Test
    fun `slow, low confidence and recovered failures make nothing`() {
        assertThat(replay.run("slow_failures")).isEmpty()
        assertThat(replay.run("low_confidence")).isEmpty()
        assertThat(replay.run("two_failures_then_response")).isEmpty()
    }

    @Test
    fun `a missing required capability blocks the analyzer and each tier state has its reason text`() {
        val descriptor = replay.descriptor
        val required = descriptor.requires.all
        assertThat(required).isNotEmpty()

        val active = ActivationPlanner.evaluate(listOf(replay.compiled), replay.inputs(required))
        assertThat(active.activeIds).containsExactly(descriptor.id)

        for (missing in required) {
            val statuses = listOf(
                AvailabilityStatus.UNAVAILABLE,
                AvailabilityStatus.NEEDS_INSTALL,
                AvailabilityStatus.UNVERIFIED,
            )
            for (status in statuses) {
                val inputs = replay.inputs(required - missing, setOf(missing), status)
                val report = ActivationPlanner.evaluate(listOf(replay.compiled), inputs)
                assertWithMessage("$missing $status").that(report.activeIds).isEmpty()
                assertThat(report.of(descriptor.id)?.blockers?.map { it.reason to it.subject })
                    .contains(BlockReason.CAPABILITY_UNAVAILABLE to missing.value)
            }
        }

        // T1 and T3 read the modem log, T2 the plaintext. T4 and T5 have no modem log.
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3)
        assertThat(descriptor.unavailable.map { it.state })
            .containsExactly(UnavailableState.UNAVAILABLE, UnavailableState.NEEDS_INSTALL, UnavailableState.UNVERIFIED)
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("auth_failure_burst_na_")
            assertWithMessage(name).that(replay.stringNames).contains(name)
        }
    }
}
