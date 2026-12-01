package dev.nightjar.mast.detection.analyzers.modem_fake_bts_blocked

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.FixtureReplay
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.resourceName
import dev.nightjar.mast.detection.analyzers.support.unavailableReason
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import nightjar.contract.v1.NetType
import org.junit.Test

/** Replay tests of the modem fake 2G tower detector (key-log type 70). Synthetic hook records only. */
class ModemFakeBtsBlockedReplayTest {
    private val replay = FixtureReplay("modem-fake-bts-blocked")

    @Test
    fun `every fixture replays to its expected findings`() {
        val names = replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "hook_record_without_network_type",
            "gsm_record",
            "arfcn_bounds",
            "repeated_records",
            "low_confidence_record",
            "record_in_attach_window",
        )
        for (name in names) {
            val fixture = replay.fixture(name)
            assertWithMessage(name).that(replay.run(fixture).map(replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `a hook record with ARFCN 62 is a strong forced 2G finding`() {
        val fixture = replay.fixture("hook_record_without_network_type")
        val event = fixture.events.events.single()
        // The hook sends no network type: the key log has none.
        assertThat(event.fake_bs_blocked?.net_type).isEqualTo(NetType.NET_TYPE_UNSPECIFIED)
        assertThat(event.fake_bs_blocked?.arfcn).isEqualTo(62)

        val finding = replay.run(fixture).single()
        assertThat(finding.reason).isEqualTo("modem_blocked_fake_bts")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.FORCED_2G)
        assertThat(finding.evidenceSeqs).containsExactly(event.seq)
    }

    @Test
    fun `the attach window gate fires on a record inside the window`() {
        val finding = replay.run("record_in_attach_window").single()
        assertThat(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isTrue()
        assertThat(replay.descriptor.gates).containsExactly(GateId.ATTACH_WINDOW, GateId.SECOND_SIM_WITNESS)
    }

    @Test
    fun `an ARFCN outside the 2G range and a low confidence record give nothing`() {
        assertThat(replay.run("arfcn_bounds").map { it.evidenceSeqs.single() }).containsExactly(1L, 2L).inOrder()
        assertThat(replay.run("low_confidence_record")).isEmpty()
    }

    @Test
    fun `without the hook the analyzer is not scheduled and shows Needs LSPosed`() {
        val descriptor = checkUnavailableStates(replay.compiled, DETECTOR)
        assertThat(descriptor.minInstallLevel).isEqualTo(InstallLevel.L3)
        assertThat(descriptor.tiers).containsExactly(Tier.T1)

        val needsHook = unavailableReason(descriptor, AvailabilityStatus.NEEDS_INSTALL)?.resourceName
        assertThat(needsHook).isEqualTo("modem_fake_bts_blocked_unavailable_l3")
        assertThat(replay.strings[checkNotNull(needsHook)]).isEqualTo("Needs LSPosed")

        val inputs = activationInputs(descriptor, mapOf(KEY_LOG to AvailabilityStatus.NEEDS_INSTALL))
        val activation = ActivationPlanner.evaluate(listOf(replay.compiled), inputs).of(descriptor.id)
        assertThat(activation?.active).isFalse()
        assertThat(activation?.blockers).contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, KEY_LOG))
    }

    @Test
    fun `on a phone of another OEM the row shows Not available on this phone`() {
        val descriptor = replay.descriptor
        val other = unavailableReason(descriptor, AvailabilityStatus.UNAVAILABLE)?.resourceName
        assertThat(other).isEqualTo("modem_fake_bts_blocked_unavailable_oem")
        assertThat(replay.strings[checkNotNull(other)]).isEqualTo("Not available on this phone")

        val inputs = activationInputs(descriptor, mapOf(KEY_LOG to AvailabilityStatus.UNAVAILABLE))
        assertThat(ActivationPlanner.evaluate(listOf(replay.compiled), inputs).activeIds).isEmpty()
    }

    @Test
    fun `any missing required capability stops the analyzer`() {
        val descriptor = replay.descriptor
        for (id in descriptor.requires.all) {
            val inputs = activationInputs(descriptor, mapOf(id.value to AvailabilityStatus.UNAVAILABLE))
            assertWithMessage(id.value).that(ActivationPlanner.evaluate(listOf(replay.compiled), inputs).activeIds)
                .isEmpty()
        }
    }

    private companion object {
        const val DETECTOR = "modem_fake_bts_blocked"
        const val KEY_LOG = "obs.okl.type70"
    }
}
