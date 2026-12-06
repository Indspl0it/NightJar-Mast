package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.IncidentType
import org.junit.Test
import java.io.File

/** The names that the shipped declarative descriptors give their findings. */
class DescriptorFindingLabelsTest {

    private fun shipped(file: String): AnalyzerDescriptor =
        AnalyzerDescriptorYaml.decode(File("src/main/assets/analyzers/$file").readText())

    @Test
    fun `a forced 2G reason has the downgrade tag, so the 2G gate and the witness apply`() {
        val labels = DescriptorFindingLabels(listOf(shipped("sib-legacy-priority.yaml")))
        val label = labels.labelFor("sib_legacy_priority", "sib_legacy_priority")
        assertThat(label?.tags).containsExactly(DescriptorFindingLabels.DOWNGRADE_TAG)
        assertThat(label?.signalKey).isEqualTo("sib_legacy_priority.sib_legacy_priority")
    }

    @Test
    fun `a move to 2G that the network type drop analyzer also reports shares its phenomenon`() {
        val labels = DescriptorFindingLabels(listOf(shipped("presecurity-redirect.yaml")))
        assertThat(labels.labelFor("presecurity_redirect", "release_to_2g_before_security")?.phenomenon)
            .isEqualTo("downgrade.to_geran")
        assertThat(labels.labelFor("presecurity_redirect", "release_to_3g_before_security")?.phenomenon)
            .isEqualTo("downgrade.to_utran")
        // The Kotlin network type drop analyzer names its own findings with the same phenomenon.
        assertThat(DescriptorFindingLabels.PHENOMENON_TO_GERAN)
            .isEqualTo(dev.nightjar.mast.detection.analyzers.network_downgrade.NetworkDowngradeAnalyzer.PHENOMENON_GERAN)
        // A different reason keeps its own phenomenon.
        assertThat(labels.labelFor("presecurity_redirect", "priority_to_2g_or_3g_before_security")?.phenomenon)
            .isEqualTo("presecurity_redirect.priority_to_2g_or_3g_before_security")
    }

    @Test
    fun `every shared phenomenon names a reason that a shipped descriptor has`() {
        val all = File("src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.name.endsWith(".yaml") }
            .map { AnalyzerDescriptorYaml.decode(it.readText()) }
        val names = all.flatMap { d -> d.signals.map { "${d.id}.${it.key}" } }.toSet()
        assertThat(names).containsAtLeastElementsIn(DescriptorFindingLabels.SHARED_PHENOMENA.keys)
    }

    @Test
    fun `other incident types tag with their key, and unknown analyzers or reasons give no label`() {
        val labels = DescriptorFindingLabels(listOf(shipped("good-radio-deregistration.yaml")))
        assertThat(labels.labelFor("good_radio_deregistration", "dereg_good_radio")?.tags)
            .containsExactly(IncidentType.SERVICE_DROPPED.key)
        assertThat(labels.labelFor("good_radio_deregistration", "no_such_reason")).isNull()
        assertThat(labels.labelFor("no_such_analyzer", "dereg_good_radio")).isNull()
        assertThat(DescriptorFindingLabels.tagsOf(IncidentType.NETWORK_DOWNGRADED))
            .containsExactly(DescriptorFindingLabels.DOWNGRADE_TAG)
        assertThat(DescriptorFindingLabels.tagsOf(IncidentType.SIM_COMMAND)).containsExactly(IncidentType.SIM_COMMAND.key)
    }
}
