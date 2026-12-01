package dev.nightjar.mast.detection.context_gates.unit

import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.bool
import dev.nightjar.mast.detection.incident_correlator.unit.int
import dev.nightjar.mast.detection.incident_correlator.unit.map
import dev.nightjar.mast.detection.incident_correlator.unit.text

/**
 * A reference model of the context gates, built only from the settings in `context-gates.yaml`.
 * The config and validation checks of this module use it. The detection module cannot depend on
 * the gate engine, so the design scenarios run through the real engine in the replay module tests.
 */
internal class GateSettings(val config: Map<String, Any>) {
    val gates: Map<String, Any> = config.map("gates")

    fun gate(id: String): Map<String, Any> = gates.map(id)

    val attachWindowSeconds: Long = seconds(gate("attach_window").text("duration"))
    val longDisconnectionSeconds: Long = seconds(gate("long_disconnection").text("min_no_service"))
    val coverageMaxGapSeconds: Long = seconds(gate("coverage_hole").text("max_gap"))
    val coverageHistorySeconds: Long = seconds(gate("coverage_hole").text("rsrp_history"))
    val coverageRsrpBelowDbm: Int = gate("coverage_hole").int("median_rsrp_below_dbm")

    /**
     * True when the coverage gate fires. [lossAtS] holds the time each SIM lost 4G or 5G, and
     * [medianRsrpDbm] the median RSRP of each SIM over the history before the loss. With fewer than
     * two SIMs the gate never fires.
     */
    fun coverageFires(lossAtS: List<Long>, medianRsrpDbm: List<Int?>): Boolean {
        if (lossAtS.isEmpty() || medianRsrpDbm.size != lossAtS.size) return false
        if (gate("coverage_hole").bool("both_sims") && lossAtS.size < 2) return false
        if (lossAtS.max() - lossAtS.min() > coverageMaxGapSeconds) return false
        return medianRsrpDbm.all { it != null && it < coverageRsrpBelowDbm }
    }

    companion object {
        fun shipped(): GateSettings = GateSettings(ConfigYaml.read("context-gates"))

        /** Seconds of a duration such as `60s`, `2m` or `3h`. */
        fun seconds(text: String): Long {
            val match = Regex("^([0-9]+)([smh])$").matchEntire(text) ?: throw AssertionError("\"$text\" is not a duration")
            val value = match.groupValues[1].toLong()
            return when (match.groupValues[2]) {
                "s" -> value
                "m" -> value * 60
                else -> value * 3_600
            }
        }
    }
}
