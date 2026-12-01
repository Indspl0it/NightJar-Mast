package dev.nightjar.mast.core.api.service.detection

import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.StateFlow

/**
 * The per-SIM context: where the phone is, what network it uses and what it knows about the place.
 *
 * Analyzers and the correlator read the context to explain a finding and to apply the gates that
 * keep normal events (roaming, a known 2G area) from raising an alarm.
 *
 * @since apiLevel 1
 */
public interface ContextService {
    /**
     * The live context of [sim], or null while the context is not known yet (at start, or for a
     * slot without a SIM). Null is "unknown": it never means "home network" or "normal".
     *
     * @throws IllegalArgumentException if [sim] is the device slot, not a SIM slot.
     */
    public fun context(sim: SimSlot): StateFlow<SimContext?>

    /**
     * The gate checks for [sim]. They serve the rule that context can lower or hold back a verdict
     * and that the user sees which context did so.
     *
     * @throws IllegalArgumentException if [sim] is the device slot, not a SIM slot.
     */
    public fun gates(sim: SimSlot): GateFunctions
}

/**
 * The gate checks of one SIM.
 *
 * A gate that cannot decide (no context yet, no learned data) reports `fired = false` with an
 * explanation key that says the context is unknown. An unknown context therefore never lowers a
 * verdict.
 *
 * @since apiLevel 1
 */
public interface GateFunctions {
    /**
     * Checks [gate] for an event at [atElapsedNs] (monotonic time since boot, in nanoseconds).
     * It never throws and never blocks: it reads only the context in memory.
     */
    public fun evaluate(gate: GateId, atElapsedNs: Long): GateResult

    /**
     * Checks every gate in [gates] for an event at [atElapsedNs]. The result holds one entry per
     * gate, in the iteration order of [gates].
     */
    public fun evaluateAll(gates: Set<GateId>, atElapsedNs: Long): List<GateResult> =
        gates.map { evaluate(it, atElapsedNs) }
}

/**
 * The key of one learned baseline.
 *
 * @property sim The SIM slot.
 * @property plmn The network as `MCC-MNC`, for example `001-01`.
 * @property metric The metric ID, for example `rejects_per_hour`.
 * @property areaKey The place key, or empty for the whole network.
 * @property bin The time bin, or [BaselineSnapshot.GLOBAL_BIN] for all hours.
 * @since apiLevel 1
 */
public data class BaselineKey(
    public val sim: SimSlot,
    public val plmn: String,
    public val metric: String,
    public val areaKey: String = "",
    public val bin: Int = BaselineSnapshot.GLOBAL_BIN,
) {
    init {
        require(!sim.isDevice) { "A baseline is about one SIM slot, not the device." }
        require(plmn.isNotEmpty()) { "A baseline key needs a network." }
        require(metric.isNotEmpty()) { "A baseline key needs a metric ID." }
        require(bin >= BaselineSnapshot.GLOBAL_BIN) { "A time bin must be ${BaselineSnapshot.GLOBAL_BIN} or more: $bin" }
    }

    public companion object {
        /** The key of [snapshot]. */
        public fun of(snapshot: BaselineSnapshot): BaselineKey =
            BaselineKey(snapshot.sim, snapshot.plmn, snapshot.metric, snapshot.areaKey, snapshot.bin)
    }
}

/**
 * Read access to the learned baselines, for analyzers that compare a value with what is normal
 * here.
 *
 * It serves the rule that NightJar learns what is normal for each SIM and place before it uses a
 * baseline to raise a finding.
 *
 * @since apiLevel 1
 */
public interface BaselineQuery {
    /**
     * The baseline with [key], or null when none is learned. It reads the in-memory copy and never
     * blocks, so analyzers can call it on their event path.
     */
    public fun snapshot(key: BaselineKey): BaselineSnapshot?

    /**
     * True while the baselines of [sim] are still learning. Also true for a SIM that the service
     * does not know, so a baseline that may not be ready is never trusted.
     */
    public fun learning(sim: SimSlot): Boolean
}
