package dev.nightjar.mast.detection.analyzers.lower_layer_loop.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopAnalyzer
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import org.junit.Test

/**
 * Replays every fixture pair of the lower-layer loop analyzer through its bundled descriptor and
 * its Kotlin analyzer. A new pair in the fixture folder runs with no change here.
 */
class LowerLayerLoopReplayTest {
    private val analyzer = BundledAnalyzers.compile(
        "lower-layer-loop",
        mapOf(LowerLayerLoopAnalyzer.ID to LowerLayerLoopAnalyzer()),
    )

    @Test
    fun `every fixture replays to its expected findings`() {
        val names = AnalyzerFixtures.dir(DETECTOR).toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
            .sorted()
        assertThat(names).containsAtLeast(
            "rlf_loop_with_good_signal",
            "rach_loop_with_good_signal",
            "ta_jump_while_stationary",
            "normal_day_isolated_failures",
            "handover_storm_dense_city",
            "new_cell_system_info_burst_no_history",
            "failures_with_missing_signal",
            "rlf_loop_after_nightjar_action",
            "failures_on_other_sim",
            "modem_restart_then_loss",
        )
        for (name in names) replayFixture(analyzer, DETECTOR, name)
    }

    private companion object {
        const val DETECTOR = "lower_layer_loop"
    }
}
