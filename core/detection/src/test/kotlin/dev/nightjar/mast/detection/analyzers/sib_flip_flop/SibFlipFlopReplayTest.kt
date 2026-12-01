package dev.nightjar.mast.detection.analyzers.sib_flip_flop

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import org.junit.Test

/** Replay tests of the system information flip-flop and barring analyzer on its fixtures. */
class SibFlipFlopReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "cell_not_barred",
            "value_tag_flips",
            "announced_changes",
        )
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `the cell check of the LTE capture makes nothing`() {
        assertThat(Replay.run("cell_not_barred")).isEmpty()
    }

    @Test
    fun `six value tag changes in eight minutes without paging make a medium flip-flop finding`() {
        val finding = Replay.run("value_tag_flips").single()
        assertThat(finding.reason).isEqualTo("sib_flip_flop")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(Replay.descriptor.gates).containsExactly(GateId.SECOND_SIM_WITNESS)
    }

    @Test
    fun `announced changes make nothing`() {
        assertThat(Replay.run("announced_changes")).isEmpty()
    }

    @Test
    fun `the descriptor has only the flip-flop reason`() {
        assertThat(Replay.descriptor.signals.map { it.key }).containsExactly("sib_flip_flop")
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
            .containsExactly(UnavailableState.UNAVAILABLE, UnavailableState.UNVERIFIED)
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("sib_flip_flop_unavailable_")
            assertWithMessage(name).that(Replay.stringNames).contains(name)
        }
    }
}
