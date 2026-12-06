package dev.nightjar.mast.detection.ml_layer.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.detection.analyzers.support.moduleFile
import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.bool
import dev.nightjar.mast.detection.incident_correlator.unit.int
import dev.nightjar.mast.detection.incident_correlator.unit.map
import dev.nightjar.mast.detection.incident_correlator.unit.resourceNames
import dev.nightjar.mast.detection.incident_correlator.unit.resourceRef
import dev.nightjar.mast.detection.incident_correlator.unit.text
import dev.nightjar.mast.detection.incident_correlator.unit.texts
import org.junit.Test

/**
 * Checks the shipped `ml-layer.yaml`. The research result of the layer is "no", so the layer ships
 * disabled, with no model and unverified on every tier. No analyzer ships, so nothing can load a
 * model or emit a signal.
 */
class MlLayerConfigTest {
    private val config = ConfigYaml.read(FILE)

    @Test
    fun `the header names the model layer kind`() {
        val header = AnalyzerConfigYaml.readHeader(ConfigYaml.text(FILE))

        assertThat(header.id).isEqualTo("ml_layer")
        assertThat(header.kind).isEqualTo(AnalyzerConfigKind.ML)
        assertThat(header.version).isAtLeast(1)
    }

    @Test
    fun `the layer is off by default and never notifies`() {
        assertThat(config.bool("default_enabled")).isFalse()
        assertThat(config.bool("notify")).isFalse()
    }

    @Test
    fun `the signal is weak and Info only`() {
        val signal = config.map("signal")

        assertThat(signal.text("key")).isEqualTo("ml_sequence_anomaly")
        assertThat(signal.text("raw")).isEqualTo("INFO")
        assertThat(signal.text("class")).isEqualTo("WEAK")
        // A stored incident type: the removed type info_only is gone.
        assertThat(signal.text("incident_type")).isEqualTo("DEVICE_INTEGRITY")
        assertThat(IncidentType.entries.map { it.name }).contains(signal.text("incident_type"))
    }

    @Test
    fun `no model ships, so the layer is unverified on every tier`() {
        val model = config.map("model")
        assertThat(model.text("file")).isEmpty()
        assertThat(model.text("sha256")).isEmpty()
        assertThat(model.int("max_size_bytes")).isAtMost(2 * 1024 * 1024)
        assertThat(model.int("max_ms_per_batch")).isAtMost(5)

        val state = config.map("state")
        assertThat(state.texts("tiers")).containsExactly("T1", "T2", "T3", "T4", "T5").inOrder()
        assertThat(state.text("status")).isEqualTo("unverified")
        assertThat(resourceRef(state.text("reason"))).isEqualTo("ml_layer_na_unverified")
    }

    @Test
    fun `the attach window gate applies and the layer is quiet during an emergency call`() {
        assertThat(config.texts("gates")).containsExactly("attach_window")
        assertThat(config.bool("quiet_during_emergency_call")).isTrue()
    }

    @Test
    fun `every text names a string of the layer strings file`() {
        val names = resourceNames(STRINGS)
        val strings = config.map("strings")
        val refs = listOf(strings.text("title"), strings.text("summary")) +
            strings.texts("innocentCauses") + strings.texts("whatToDo") + config.map("state").text("reason")
        for (ref in refs) {
            assertWithMessage(ref).that(names).contains(resourceRef(ref))
        }
        assertThat(names).containsExactly(
            "ml_layer_title",
            "ml_layer_summary",
            "ml_layer_innocent_model",
            "ml_layer_todo_review",
            "ml_layer_na_unverified",
        )
    }

    @Test
    fun `no analyzer of the layer ships while no model passed the research`() {
        // The analyzer folder sits next to the analyzers of the other detectors.
        val analyzers = moduleFile("src/main/kotlin/dev/nightjar/mast/detection/analyzers")
        assertThat(analyzers.resolve("ml_layer").exists()).isFalse()
        assertThat(moduleFile("src/main/assets/analyzers").resolve("ml-layer.yaml").exists()).isFalse()
    }

    private companion object {
        const val FILE = "ml-layer"
        const val STRINGS = "ml_layer"
    }
}
