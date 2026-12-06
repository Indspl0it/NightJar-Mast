package dev.nightjar.mast.detection.baselines.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.bool
import dev.nightjar.mast.detection.incident_correlator.unit.double
import dev.nightjar.mast.detection.incident_correlator.unit.int
import dev.nightjar.mast.detection.incident_correlator.unit.map
import dev.nightjar.mast.detection.incident_correlator.unit.maps
import dev.nightjar.mast.detection.incident_correlator.unit.resourceNames
import dev.nightjar.mast.detection.incident_correlator.unit.resourceRef
import dev.nightjar.mast.detection.incident_correlator.unit.stringTexts
import dev.nightjar.mast.detection.incident_correlator.unit.text
import dev.nightjar.mast.detection.incident_correlator.unit.texts
import org.junit.Test

/** Checks the shipped `baselines.yaml` against the settings that the design names. */
class BaselinesConfigTest {
    private val config = ConfigYaml.read(FILE)

    @Test
    fun `the header names the baseline config kind`() {
        val header = AnalyzerConfigYaml.readHeader(ConfigYaml.text(FILE))

        assertThat(header.id).isEqualTo("baselines")
        assertThat(header.kind).isEqualTo(AnalyzerConfigKind.BASELINE_CONFIG)
        assertThat(header.version).isAtLeast(1)
    }

    @Test
    fun `keys, bins, history and learning are the design values`() {
        assertThat(config.texts("key")).containsExactly("sim_iccid_hash", "home_plmn").inOrder()
        assertThat(config.text("bins")).isEqualTo("weekday_x_hour")
        assertThat(config.int("history_days")).isEqualTo(28)
        // One rule with the area learning: 3 days.
        assertThat(config.int("learning_days")).isEqualTo(3)
        assertThat(config.int("learning_days")).isLessThan(config.int("history_days"))
    }

    @Test
    fun `drift follows an average and resets on a SIM or operator change`() {
        val drift = config.map("drift")

        assertThat(drift.text("method")).isEqualTo("ewma")
        val alphaKey = drift.keys.single { it.startsWith("alpha") }
        assertThat(alphaKey).isEqualTo("alpha_per_day")
        assertWithMessage(alphaKey).that(drift.double(alphaKey)).isEqualTo(0.1)
        assertThat(drift.texts("reset_on")).containsExactly("operator_change", "sim_change")
    }

    @Test
    fun `the above-baseline test is the Poisson tail with the five times rule`() {
        assertThat(config.bool("exclude_bins_in_open_incident")).isTrue()
        assertThat(config.text("test")).isEqualTo("poisson_tail")
        assertThat(config.double("p_threshold")).isEqualTo(0.001)
        assertThat(config.double("min_multiplier")).isEqualTo(5.0)
    }

    @Test
    fun `each metric reads a real event type and the design metrics are all there`() {
        val metrics = config.maps("metrics")
        val ids = metrics.map { it.text("id") }

        assertThat(ids).containsNoDuplicates()
        for (metric in metrics) {
            val id = metric.text("id")
            assertWithMessage(id).that(id).matches("[a-z][a-z0-9_]*")
            assertWithMessage(id).that(EventTypeNames.ALL).contains(metric.text("source"))
            assertWithMessage(id).that(metric.text("unit")).isNotEmpty()
        }
        // Identity exposure, reject rate, modem log packet rate and modem restarts.
        assertThat(metrics.map { it.text("source") }).containsExactly(
            "IdentityRequested",
            "RejectReceived",
            "EncryptedLogMeta",
            "ModemCrash",
        ).inOrder()
        // The modem log packet rate has one baseline for each log code.
        assertThat(metrics.single { it.text("source") == "EncryptedLogMeta" }.text("qualifier")).isEqualTo("log_code")
        // A metric that the engine does not have yet is listed as not available, never dropped quietly.
        assertThat(config.texts("not_available_metrics")).contains("auth_failure_rate")
        assertThat(config.texts("not_available_metrics")).containsNoneIn(ids)
    }

    @Test
    fun `the texts name strings of the baselines strings file with their arguments`() {
        val names = resourceNames(STRINGS)
        val texts = stringTexts(STRINGS)
        val refs = mapOf(
            "learning_text" to "baselines_learning",
            "above_baseline_text" to "baselines_reason_above_baseline",
            "reset_text" to "baselines_reset",
        )
        for ((key, name) in refs) {
            assertWithMessage(key).that(resourceRef(config.text(key))).isEqualTo(name)
            assertWithMessage(key).that(names).contains(name)
        }
        // The days with data and the days to learn are both arguments, so the text never holds a number
        // that can differ from learning_days.
        assertThat(texts["baselines_learning"]).contains("%1\$d")
        assertThat(texts["baselines_learning"]).contains("%2\$d")
        assertThat(texts["baselines_learning"]).doesNotContainMatch("(?<!%)[0-9]+ days")
        assertThat(texts["baselines_learning"]).contains("of %2\$d days")
        assertThat(texts["baselines_reason_above_baseline"]).contains("%1\$s")
        assertThat(texts["baselines_reason_above_baseline"]).contains("%2\$s")
        assertThat(texts["baselines_reason_above_baseline"]).contains("%3\$s")
        assertThat(texts["baselines_reset"]).doesNotContain("%")
    }

    private companion object {
        const val FILE = "baselines"
        const val STRINGS = "baselines"
    }
}
