package dev.nightjar.mast.detection.context_gates.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.bool
import dev.nightjar.mast.detection.incident_correlator.unit.int
import dev.nightjar.mast.detection.incident_correlator.unit.map
import dev.nightjar.mast.detection.incident_correlator.unit.resourceNames
import dev.nightjar.mast.detection.incident_correlator.unit.resourceRef
import dev.nightjar.mast.detection.incident_correlator.unit.text
import dev.nightjar.mast.detection.incident_correlator.unit.texts
import org.junit.Assert.assertThrows
import org.junit.Test

/** Checks the shipped `context-gates.yaml` against the settings that the design names. */
class ContextGatesConfigTest {
    private val settings = GateSettings.shipped()

    @Test
    fun `the header names the gate config kind`() {
        val header = AnalyzerConfigYaml.readHeader(ConfigYaml.text(FILE))

        assertThat(header.id).isEqualTo("context_gates")
        assertThat(header.kind).isEqualTo(AnalyzerConfigKind.GATE_CONFIG)
        assertThat(header.version).isAtLeast(1)
    }

    @Test
    fun `the file configures every design gate`() {
        assertThat(settings.gates.keys).containsExactly(
            "attach_window",
            "long_disconnection",
            "roaming_foreign_plmn",
            "two_g_normal_here",
            "coverage_hole",
            "second_sim_witness",
        )
        // Every gate except the long disconnection helper is a gate that findings can carry.
        for (id in settings.gates.keys - "long_disconnection") {
            assertWithMessage(id).that(GateId.fromId(id)).isNotNull()
        }
    }

    @Test
    fun `the attach window opens for 2 minutes after each start event`() {
        val gate = settings.gate("attach_window")

        assertThat(settings.attachWindowSeconds).isEqualTo(120)
        assertThat(gate.texts("opened_by")).containsExactly(
            "boot", "airplane_mode_off", "sim_insert", "modem_restart", "long_disconnection_end",
        )
    }

    @Test
    fun `a long disconnection is 30 minutes without service and opens the attach window`() {
        assertThat(settings.longDisconnectionSeconds).isEqualTo(30 * 60)
        assertThat(settings.gate("long_disconnection").text("opens")).isEqualTo("attach_window")
    }

    @Test
    fun `roaming needs a foreign tower network and the roaming service state`() {
        val gate = settings.gate("roaming_foreign_plmn")

        assertThat(gate.bool("tower_plmn_not_home")).isTrue()
        assertThat(gate.bool("equivalent_plmns_are_home")).isTrue()
        assertThat(gate.bool("service_state_roaming")).isTrue()
    }

    @Test
    fun `the 2G gate reads the learned state and lowers downgrade signals only`() {
        val gate = settings.gate("two_g_normal_here")

        assertThat(gate.text("learned_state")).isEqualTo("two_g_normal_here")
        assertThat(gate.texts("tags")).containsExactly("downgrade")
    }

    @Test
    fun `the coverage gate needs both SIMs, 30 seconds and weak signal`() {
        val gate = settings.gate("coverage_hole")

        assertThat(gate.bool("both_sims")).isTrue()
        assertThat(settings.coverageMaxGapSeconds).isEqualTo(30)
        assertThat(settings.coverageRsrpBelowDbm).isEqualTo(-110)
        assertThat(gate.int("median_rsrp_below_dbm")).isEqualTo(-110)
        assertThat(settings.coverageHistorySeconds).isEqualTo(60)
    }

    @Test
    fun `the second SIM witness reads its rules from the witness config`() {
        val gate = settings.gate("second_sim_witness")

        assertThat(gate.bool("both_sims")).isTrue()
        assertThat(gate.text("rules_from")).isEqualTo(AnalyzerConfigKind.WITNESS_CONFIG.yamlName)
        val witness = AnalyzerConfigYaml.readHeader(ConfigYaml.text("second-sim-witness"))
        assertThat(witness.kind).isEqualTo(AnalyzerConfigKind.WITNESS_CONFIG)
    }

    @Test
    fun `each gate line is a string of the gates strings file, and every string is used`() {
        val names = resourceNames(STRINGS)
        val lines = settings.gates.keys.mapNotNull { id ->
            settings.gate(id).takeIf { it.containsKey("line") }?.let { resourceRef(it.text("line")) }
        }

        assertThat(lines).containsExactly(
            "context_gates_gate_attach",
            "context_gates_gate_long_disconnect",
            "context_gates_gate_roaming",
            "context_gates_gate_two_g",
            "context_gates_gate_coverage",
        )
        assertThat(names).containsExactlyElementsIn(lines)
        // The witness has its own strings in its own config.
        assertThat(settings.gate("second_sim_witness").containsKey("line")).isFalse()
        assertThat(settings.config.map("gates").keys).contains("second_sim_witness")
    }

    @Test
    fun `durations read in seconds, minutes and hours and refuse other text`() {
        assertThat(GateSettings.seconds("60s")).isEqualTo(60)
        assertThat(GateSettings.seconds("2m")).isEqualTo(120)
        assertThat(GateSettings.seconds("3h")).isEqualTo(10_800)
        for (bad in listOf("", "2", "m", "-1s", "1.5m", "2 m", "1d")) {
            assertThrows(AssertionError::class.java) { GateSettings.seconds(bad) }
        }
    }

    private companion object {
        const val FILE = "context-gates"
        const val STRINGS = "context_gates"
    }
}
