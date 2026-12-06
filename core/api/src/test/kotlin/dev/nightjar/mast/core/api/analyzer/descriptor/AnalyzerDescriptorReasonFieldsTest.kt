package dev.nightjar.mast.core.api.analyzer.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples.IDENTITY_REQUEST
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples.replaced
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.finding.ReasonStrings
import dev.nightjar.mast.core.api.model.detection.GateId
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

/**
 * The optional per-reason strings and per-reason gates of an analyzer descriptor. Descriptors
 * without them must decode as before.
 */
class AnalyzerDescriptorReasonFieldsTest {

    private fun withSignals(block: String): String = replaced(IDENTITY_REQUEST, "signals", block)

    private fun problemsOf(yaml: String): List<AnalyzerDescriptorProblem> =
        assertThrows(AnalyzerDescriptorException::class.java) { AnalyzerDescriptorYaml.decode(yaml) }.problems

    private val signalsWithReasonFields = """
        signals:
          - key: imsi_before_security
            raw: HIGH
            class: STRONG
            incident_type: SIM_ID_REQUESTED
            gates: [attach_window]
            strings:
              title: "@string/identity_request_imsi_title"
              summary: "@string/identity_request_imsi_summary"
          - key: imsi_in_attach_window_abroad
            raw: LOW
            incident_type: SIM_ID_REQUESTED
            gates: []
          - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
    """

    @Test
    fun aDescriptorWithoutTheNewFieldsDecodesAsBefore() {
        val d = AnalyzerSamples.identityRequest()

        assertThat(d.signals.map { it.gates }).containsExactly(null, null, null)
        assertThat(d.signals.map { it.strings }).containsExactly(null, null, null)
        assertThat(d.reasonStrings).isEmpty()
        assertThat(d.gatesFor("imsi_before_security")).isEqualTo(d.gates)
    }

    @Test
    fun perReasonStringsDecode() {
        val d = AnalyzerDescriptorYaml.decode(withSignals(signalsWithReasonFields))

        val expected = ReasonStrings(
            StringRef("@string/identity_request_imsi_title"),
            StringRef("@string/identity_request_imsi_summary"),
        )
        assertThat(d.signalFor("imsi_before_security")?.strings).isEqualTo(expected)
        assertThat(d.reasonStrings).containsExactly("imsi_before_security", expected)
    }

    @Test
    fun perReasonGatesReplaceTheDescriptorGates() {
        val d = AnalyzerDescriptorYaml.decode(withSignals(signalsWithReasonFields))

        assertThat(d.gatesFor("imsi_before_security")).containsExactly(GateId.ATTACH_WINDOW)
        // An empty list is a value: no gates for that reason.
        assertThat(d.gatesFor("imsi_in_attach_window_abroad")).isEmpty()
        // No list: the descriptor-wide gates apply.
        assertThat(d.gatesFor("imei_after_security")).isEqualTo(d.gates)
        // A reason without a signals entry also uses the descriptor-wide gates.
        assertThat(d.gatesFor("no_such_reason")).isEqualTo(d.gates)
    }

    @Test
    fun reasonStringsNeedBothTitleAndSummary() {
        val yaml = withSignals(
            """
            signals:
              - key: imsi_before_security
                raw: HIGH
                incident_type: SIM_ID_REQUESTED
                strings: { title: "@string/identity_request_imsi_title" }
              - { key: imsi_in_attach_window_abroad, raw: LOW, incident_type: SIM_ID_REQUESTED }
              - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
            """,
        )

        assertThat(problemsOf(yaml)).isNotEmpty()
    }

    @Test
    fun reasonStringsMustBeStringReferences() {
        val yaml = withSignals(
            """
            signals:
              - key: imsi_before_security
                raw: HIGH
                incident_type: SIM_ID_REQUESTED
                strings: { title: "Plain text", summary: "@string/identity_request_imsi_summary" }
              - { key: imsi_in_attach_window_abroad, raw: LOW, incident_type: SIM_ID_REQUESTED }
              - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
            """,
        )

        assertThat(problemsOf(yaml)).isNotEmpty()
    }

    @Test
    fun anUnknownPerReasonGateIsRefused() {
        val yaml = withSignals(
            """
            signals:
              - { key: imsi_before_security, raw: HIGH, incident_type: SIM_ID_REQUESTED, gates: [no_such_gate] }
              - { key: imsi_in_attach_window_abroad, raw: LOW, incident_type: SIM_ID_REQUESTED }
              - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
            """,
        )

        assertThat(problemsOf(yaml)).isNotEmpty()
    }

    @Test
    fun aRepeatedPerReasonGateIsAProblem() {
        val yaml = withSignals(
            """
            signals:
              - key: imsi_before_security
                raw: HIGH
                incident_type: SIM_ID_REQUESTED
                gates: [attach_window, attach_window]
              - { key: imsi_in_attach_window_abroad, raw: LOW, incident_type: SIM_ID_REQUESTED }
              - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
            """,
        )

        assertThat(problemsOf(yaml).map { it.path }).contains("signals[0].gates")
    }

    @Test
    fun everyBundledDescriptorStillDecodes() {
        // The test runs in the core/api module folder. The bundled descriptors are in the
        // detection module next to it.
        val folder = File(System.getProperty("user.dir"), "../detection/src/main/assets/analyzers")
        val files = folder.listFiles { file -> file.name.endsWith(".yaml") }.orEmpty().sortedBy { it.name }
        assertThat(files).isNotEmpty()

        for (file in files) {
            val d = AnalyzerDescriptorYaml.decode(file.readText())
            assertThat(d.id).isNotEmpty()
            // Bundled descriptors set no per-reason gates or strings yet, so nothing changes for them.
            for (signal in d.signals) {
                assertThat(d.gatesFor(signal.key)).isEqualTo(signal.gates ?: d.gates)
            }
        }
    }
}
