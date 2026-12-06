package dev.nightjar.mast.detection.analyzers.good_radio_deregistration.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.good_radio_deregistration.GoodRadioDeregistrationAnalyzer
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.ReplayWorld
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import org.junit.Test

/**
 * Replays every fixture pair of the deregistration-with-good-radio analyzer through its bundled
 * descriptor and its Kotlin analyzer. A new pair in the fixture folder runs with no change here.
 */
class GoodRadioDeregistrationReplayTest {
    private val analyzer = BundledAnalyzers.compile(
        "good-radio-deregistration",
        mapOf(GoodRadioDeregistrationAnalyzer.ID to GoodRadioDeregistrationAnalyzer()),
    )

    @Test
    fun `every fixture replays to its expected findings`() {
        val names = AnalyzerFixtures.dir(DETECTOR).toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
            // The dual-SIM fixtures need a world with the other SIM: the next test runs them.
            .filterNot { it.startsWith(DUAL_SIM_PREFIX) }
            .sorted()
        assertThat(names).containsAtLeast(
            "dereg_good_radio_strong_signal",
            "dereg_network_detach_with_cause",
            "normal_day_registered",
            "travel_roaming_new_towers",
            "handover_storm_dense_city",
            "after_airplane_mode",
            "after_user_sim_change",
            "after_attach_reject",
            "after_user_network_type_change",
            "after_nightjar_action",
            "low_confidence_loss",
            "signal_not_reported",
            "weak_signal_loss",
            "loss_with_no_sim_present",
            "loss_in_first_minute",
            "registration_denied",
            "modem_restart_then_loss",
        )
        for (name in names) replayFixture(analyzer, DETECTOR, name)
    }

    /** The world of SIM 1 (slot 0, operator 001-01) with the other SIM (slot 1, operator 001-02) in [state]. */
    private fun worldWithOtherSim(state: RegistrationState.State) = ReplayWorld(
        replaySimContext().copy(
            otherSim = SimContextSummary(
                sim = SimSlot(1),
                servingPlmn = Plmn("001", "02"),
                netType = NetType.NET_TYPE_LTE,
                cellKey = null,
                securityState = null,
                registrationState = state,
                roaming = false,
            ),
        ),
    )

    @Test
    fun `a loss on a phone with two SIMs on different operators needs the other SIM without service`() {
        val names = AnalyzerFixtures.dir(DETECTOR).toFile().list().orEmpty()
            .filter { it.startsWith(DUAL_SIM_PREFIX) && it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsExactly("dual_sim_both_lost_other_operator", "dual_sim_other_sim_in_service")
        replayFixture(analyzer, DETECTOR, "dual_sim_both_lost_other_operator", worldWithOtherSim(RegistrationState.State.STATE_NO_SERVICE))
        replayFixture(analyzer, DETECTOR, "dual_sim_other_sim_in_service", worldWithOtherSim(RegistrationState.State.STATE_REGISTERED_HOME))
    }

    private companion object {
        const val DETECTOR = "good_radio_deregistration"
        const val DUAL_SIM_PREFIX = "dual_sim_"
    }
}
