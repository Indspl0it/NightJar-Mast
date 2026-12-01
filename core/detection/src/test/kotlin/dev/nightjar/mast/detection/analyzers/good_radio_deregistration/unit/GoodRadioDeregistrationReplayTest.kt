package dev.nightjar.mast.detection.analyzers.good_radio_deregistration.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.analyzers.good_radio_deregistration.GoodRadioDeregistrationAnalyzer
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replayFixture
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

    private companion object {
        const val DETECTOR = "good_radio_deregistration"
    }
}
