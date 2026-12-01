package dev.nightjar.mast.detection.incident_correlator.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml
import org.junit.Test

/** Checks the shipped `incident-correlator.yaml` against the settings that the design names. */
class IncidentCorrelatorConfigTest {
    private val settings = CorrelationSettings.shipped()
    private val config = settings.config

    @Test
    fun `the header names the correlation config kind`() {
        val header = AnalyzerConfigYaml.readHeader(ConfigYaml.text(FILE))

        assertThat(header.id).isEqualTo("incident_correlator")
        assertThat(header.kind).isEqualTo(AnalyzerConfigKind.CORRELATION_CONFIG)
        assertThat(header.version).isAtLeast(1)
    }

    @Test
    fun `the window, closing, folding and lookback times are the design values`() {
        assertThat(config.int("window_minutes")).isEqualTo(10)
        assertThat(config.int("close_after_quiet_minutes")).isEqualTo(15)
        assertThat(config.int("fold_same_signature_minutes")).isEqualTo(30)
        assertThat(config.int("status_lookback_hours")).isEqualTo(24)
        // An incident closes only after the window: a quiet gap that ends the window never closes
        // an incident before its window is over.
        assertThat(settings.closeAfterQuietMinutes).isAtLeast(settings.windowMinutes)
    }

    @Test
    fun `signals group by SIM and tower cluster`() {
        assertThat(config.texts("group_by")).containsExactly("sim", "tower_cluster").inOrder()
        val cluster = config.map("tower_cluster")
        assertThat(cluster.bool("same_node_id")).isTrue()
        assertThat(cluster.int("same_tac_and_arfcn_within_m")).isEqualTo(1000)
    }

    @Test
    fun `the verdict rules are the corroboration rules, in evaluation order`() {
        val rules = settings.rules.map { listOf(it.verdict, it.min, it.max, it.sameTower) }

        assertThat(rules).containsExactly(
            listOf(Verdict.LIKELY_ATTACK, mapOf("strong" to 2), emptyMap<String, Int>(), false),
            listOf(Verdict.LIKELY_ATTACK, mapOf("strong" to 1, "medium" to 1), emptyMap<String, Int>(), false),
            listOf(Verdict.LIKELY_ATTACK, mapOf("strong" to 1, "weak" to 2), emptyMap<String, Int>(), true),
            listOf(Verdict.WORTH_A_LOOK, mapOf("strong" to 1), mapOf("strong" to 1), false),
            listOf(Verdict.WORTH_A_LOOK, mapOf("medium" to 2), emptyMap<String, Int>(), false),
            listOf(Verdict.WORTH_A_LOOK, mapOf("medium" to 1, "weak" to 1), emptyMap<String, Int>(), true),
        ).inOrder()
        assertThat(settings.defaultVerdict).isEqualTo(Verdict.INFO)
        assertThat(settings.notifyMinVerdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `counting, gate and repeat settings are the design values`() {
        assertThat(settings.dedupe).isEqualTo("source_event")
        assertThat(settings.sameDetectorRepeat).isEqualTo("count_once")
        assertThat(settings.gatesLowerSteps).isEqualTo(1)
        assertThat(settings.gatesMayRaise).isFalse()
    }

    @Test
    fun `every reason names a string of the correlator strings file`() {
        val strings = resourceNames(STRINGS)
        val reasons = settings.rules.map { it.reason }

        assertThat(reasons).containsExactly(
            "incident_correlator_reason_two_strong",
            "incident_correlator_reason_strong_medium",
            "incident_correlator_reason_strong_weak",
            "incident_correlator_reason_one_strong",
            "incident_correlator_reason_two_medium",
            "incident_correlator_reason_medium_weak",
        ).inOrder()
        for (reason in reasons) assertWithMessage(reason).that(strings).contains(reason)

        val folded = resourceRef(config.text("folded_reason"), "plurals")
        assertThat(folded).isEqualTo("incident_correlator_reason_folded")
        assertThat(resourceNames(STRINGS, "plurals")).contains(folded)
    }

    @Test
    fun `the correlator has no card of its own`() {
        val names = resourceNames(STRINGS)
        assertThat(names.filter { it.endsWith("_title") || it.contains("_innocent") || it.contains("_todo") }).isEmpty()
        assertThat(config.keys).containsNoneOf("strings", "title", "innocentCauses", "whatToDo")
    }

    private companion object {
        const val FILE = "incident-correlator"
        const val STRINGS = "incident_correlator"
    }
}
