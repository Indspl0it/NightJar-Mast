package dev.nightjar.mast.detection.context_gates.validation

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.moduleFile
import dev.nightjar.mast.detection.context_gates.unit.GateSettings
import dev.nightjar.mast.detection.incident_correlator.unit.bool
import org.junit.Test

/**
 * Validates the gate settings against the bundled analyzer descriptors: every gate that an analyzer
 * asks for has settings, every configured gate is used, and the gates that need two SIMs say so,
 * so a single-SIM phone never fires them.
 */
class ContextGatesValidationTest {
    private val settings = GateSettings.shipped()

    private val descriptors: List<AnalyzerDescriptor> by lazy {
        moduleFile("src/main/assets/analyzers").list().orEmpty()
            .filter { it.endsWith(".yaml") }
            .sorted()
            .map { BundledAnalyzers.descriptor(it.removeSuffix(".yaml")) }
    }

    /** Every gate that each descriptor can check: the descriptor-wide list and the per-signal lists. */
    private fun gatesOf(descriptor: AnalyzerDescriptor): Set<GateId> =
        (descriptor.gates + descriptor.signals.flatMap { it.gates.orEmpty() }).toSet()

    @Test
    fun `every gate that an analyzer asks for has settings`() {
        assertThat(descriptors).isNotEmpty()
        for (descriptor in descriptors) {
            for (gate in gatesOf(descriptor)) {
                assertWithMessage("${descriptor.id} asks for ${gate.id}").that(settings.gates.keys).contains(gate.id)
            }
        }
    }

    @Test
    fun `every configured gate is used by an analyzer`() {
        val used = descriptors.flatMap { gatesOf(it) }.map { it.id }.toSet()
        for (gate in settings.gates.keys - "long_disconnection") {
            assertWithMessage(gate).that(used).contains(gate)
        }
    }

    @Test
    fun `the gates that need two SIMs say so`() {
        for (gate in listOf("coverage_hole", "second_sim_witness")) {
            assertWithMessage(gate).that(settings.gate(gate).bool("both_sims")).isTrue()
        }
        assertThat(settings.coverageFires(listOf(0L), listOf(-130))).isFalse()
    }

    @Test
    fun `the attach gate is on the analyzers that the design names and no analyzer lists a call gate`() {
        val byId = descriptors.associateBy { it.id }
        assertThat(gatesOf(byId.getValue("null_cipher"))).contains(GateId.ATTACH_WINDOW)
        assertThat(gatesOf(byId.getValue("identity_request"))).contains(GateId.ATTACH_WINDOW)
        for (descriptor in descriptors) {
            assertWithMessage(descriptor.id).that(gatesOf(descriptor).map { it.id }).doesNotContain("emergency_session")
        }
    }
}
