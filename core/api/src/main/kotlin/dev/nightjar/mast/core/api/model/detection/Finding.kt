package dev.nightjar.mast.core.api.model.detection

import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence

/**
 * One result of one analyzer run. Correlation folds findings into incidents.
 *
 * This is the one finding record of the app. The detection engine, correlation, the store and the
 * user interface all use it.
 *
 * @property analyzerId the descriptor ID of the analyzer that made this finding.
 * @property analyzerVersion the descriptor version of that analyzer.
 * @property sim the SIM slot the finding is about, or [SimSlot.DEVICE] when it is about the device.
 * @property rawSeverity the analyzer severity. Users never see it.
 * @property signalClass how much this finding counts towards the incident verdict.
 * @property incidentType the incident type this finding belongs to.
 * @property reason the key of the reason text in the analyzer descriptor. It is not user text.
 * @property signalKey the verdict-model signal key of this finding.
 * @property phenomenon the observed behaviour, as the analyzer descriptor names it.
 * @property tags the behaviour tags of this finding, for example `downgrade`. Gates and the second
 *   SIM witness match on these tags.
 * @property clusterKey the key of the tower cluster that the serving cell belongs to, or
 *   [NO_CLUSTER] for a device-wide finding that has no tower cluster.
 * @property evidenceSeqs the sequence numbers of the events that support this finding. Never empty.
 * @property gatesEvaluated the result of each gate that was checked for this finding, one entry
 *   per gate.
 * @property rateBased true when the finding comes from a rate over a time window and not from one
 *   event sequence.
 * @property confidence the confidence of the evidence, limited by the confidence of its sources.
 * @property cellKey the serving cell when the finding was made, or null when it is not known.
 * @property tsElapsedNs the time of the finding, in nanoseconds of elapsed real time since the
 *   current boot. Use it only to order events within one boot. A finding from an earlier boot
 *   gets a value recomputed against the current boot, so the value can be negative.
 * @property tsEpochMs the wall-clock time of the finding, in milliseconds since the Unix epoch.
 *   Storage and the user interface use this time. The wall clock can jump, so never use it to
 *   order events within one boot.
 * @property formatArgs the arguments for the placeholders of the reason strings, in placeholder
 *   order. Empty when the reason strings have no placeholders. Never holds a raw identifier.
 * @property sourceEventSeq the sequence number of the event that triggered this finding, or null
 *   when it is not known (for example a finding of a timer step, or a finding stored before this
 *   field existed). Two findings on one SIM, of one incident type, that name the same triggering
 *   event count once in the correlator, at the higher class. Supporting evidence in
 *   [evidenceSeqs] never counts as the source event.
 * @property sourceEventSource the proto number of the source of the triggering event. The event
 *   number is unique only per backend and source, so the correlator compares it together with
 *   [sourceEventBackend]. Null when not known.
 * @property sourceEventBackend the backend name of the triggering event, or null when not known.
 *
 * @since apiLevel 1
 */
public data class Finding(
    public val analyzerId: String,
    public val analyzerVersion: Int,
    public val sim: SimSlot,
    public val rawSeverity: RawSeverity,
    public val signalClass: SignalClass,
    public val incidentType: IncidentType,
    public val reason: String,
    public val signalKey: String,
    public val phenomenon: String,
    public val tags: List<String>,
    public val clusterKey: String,
    public val evidenceSeqs: List<Long>,
    public val gatesEvaluated: List<GateResult>,
    public val rateBased: Boolean,
    public val confidence: Confidence,
    public val cellKey: CellKey?,
    public val tsElapsedNs: Long,
    public val tsEpochMs: Long,
    public val formatArgs: List<FindingFormatArg> = emptyList(),
    public val sourceEventSeq: Long? = null,
    public val sourceEventSource: Int? = null,
    public val sourceEventBackend: String? = null,
) {
    init {
        require(analyzerId.isNotBlank()) { "A finding needs an analyzer ID." }
        require(analyzerVersion >= 0) { "An analyzer version cannot be negative: $analyzerVersion" }
        require(reason.isNotBlank()) { "A finding needs a reason key." }
        require(signalKey.isNotBlank()) { "A finding needs a signal key." }
        require(phenomenon.isNotBlank()) { "A finding needs a phenomenon." }
        require(clusterKey.isNotBlank()) { "A finding needs a cluster key." }
        require(confidence != Confidence.CONFIDENCE_UNSPECIFIED) { "A finding needs a known confidence." }
        require(evidenceSeqs.isNotEmpty()) { "A finding needs at least one evidence event." }
        require(gatesEvaluated.map { it.id }.toSet().size == gatesEvaluated.size) {
            "A finding holds at most one result per gate."
        }
        require(tsEpochMs >= 0) { "A finding wall-clock time cannot be before the epoch: $tsEpochMs" } }

    /** Returns the result of [gate], or null when that gate was not checked. */
    public fun gateResult(gate: GateId): GateResult? = gatesEvaluated.firstOrNull { it.id == gate }

    public companion object {
        /**
         * The [clusterKey] of a device-wide finding that has no tower cluster.
         *
         * Folding and the second SIM witness never match this value, so device-wide findings
         * never join or witness each other through a shared cluster.
         */
        public const val NO_CLUSTER: String = "none"
    }
}
