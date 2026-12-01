package dev.nightjar.mast.detection.ml_layer.validation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.analyzers.support.moduleFile
import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.bool
import dev.nightjar.mast.detection.incident_correlator.unit.map
import dev.nightjar.mast.detection.incident_correlator.unit.text
import org.junit.Test

/**
 * The validation record of the model layer. The false-alarm check reports the Info rate on 7 days
 * of recorder data and the replay check reports the score separation on the public attack
 * corpora. Neither data set is in the repository, so both are recorded as not run with no number,
 * and the layer stays off by default.
 */
class MlLayerValidationTest {
    private val config = ConfigYaml.read("ml-layer")

    @Test
    fun `the descriptor records both checks as not run with no number`() {
        val validation = config.map("validation")

        assertThat(validation.text("fp_check")).isEqualTo("not_run")
        assertThat(validation.text("info_rows_per_day_per_sim")).isEqualTo("null")
        assertThat(validation.text("replay_check")).isEqualTo("not_run")
        assertThat(validation.text("separation_auc")).isEqualTo("null")
    }

    @Test
    fun `the layer stays off by default whatever the checks give`() {
        assertThat(config.bool("default_enabled")).isFalse()
    }

    @Test
    fun `the validation record says no and names the missing data`() {
        val text = moduleFile("src/test/resources/ml_layer/validation/layer-status.yaml").readText()

        assertThat(text).contains("answer: no")
        assertThat(text).contains("benign_data:")
        assertThat(text).contains("attack_data:")
    }
}
