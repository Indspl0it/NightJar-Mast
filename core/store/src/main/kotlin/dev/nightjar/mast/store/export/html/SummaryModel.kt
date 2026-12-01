package dev.nightjar.mast.store.export.html

import dev.nightjar.mast.store.export.redact.RedactionProfile

/**
 * The content of the evidence summary, without text. The HTML renderer and the PDF renderer both
 * draw this model, so the two files always show the same facts.
 *
 * The model holds only codes, counts, times and network names that the builder checked. It holds
 * no free text from the records, so no identifier can reach the summary through it.
 *
 * @property createdMs when the bundle was made, in UTC epoch milliseconds.
 * @property fromMs the start of the exported range, or null for an incident selection.
 * @property toMs the end of the exported range, or null for an incident selection.
 * @property redaction the redaction profile of the bundle. The summary states it.
 * @property recordCount the number of records in the bundle.
 * @property chainHead the lower-case hex hash of the last record, or null when it is not known yet.
 * @property incidents the incidents, oldest first.
 * @property deviceModel the device model name, for example `CPH2649`, or null when it is not known. The
 * builder keeps only a short name of letters, digits and a few marks, so no identifier can pass.
 */
data class SummaryModel(
    val createdMs: Long,
    val fromMs: Long?,
    val toMs: Long?,
    val redaction: RedactionProfile,
    val recordCount: Long,
    val chainHead: String?,
    val incidents: List<IncidentSummary>,
    val deviceModel: String? = null,
)

/** The verdict of an incident in the summary. */
enum class SummaryVerdict(val code: Int?) {
    LIKELY_ATTACK(2),
    WORTH_A_LOOK(1),
    INFO(0),

    /** The record holds no verdict code that the summary knows. */
    UNKNOWN(null),
    ;

    companion object {
        /** The verdict for the stored [code], or [UNKNOWN]. */
        fun of(code: Long?): SummaryVerdict = entries.firstOrNull { it.code != null && it.code.toLong() == code } ?: UNKNOWN
    }
}

/** A network type level of the network ladder, from the top (5G) to the bottom (2G). */
enum class NetLevel(val cellKeyNet: Set<String>, val rank: Int) {
    NR(setOf("nr"), 0),
    LTE(setOf("lte"), 1),
    UMTS(setOf("umts"), 2),
    GSM(setOf("gsm"), 3),
    SATELLITE(setOf("ntn_iot", "ntn_nr"), 4),
    ;

    companion object {
        /** The level of the cell key network name [net], or null. */
        fun ofCellKeyNet(net: String?): NetLevel? = entries.firstOrNull { net in it.cellKeyNet }
    }
}

/**
 * The network of an incident.
 *
 * @property level the network type, or null when it is not known.
 * @property plmn the network code `MCC-MNC`, or null when it is not known.
 */
data class NetworkLabel(val level: NetLevel?, val plmn: String?)

/** One step of the network ladder: from [tsMs] on, the phone used [level]. */
data class LadderPoint(val tsMs: Long, val level: NetLevel)

/** The incident chart: the network ladder around an incident. */
sealed interface StoryChart {
    /**
     * The network-type ladder.
     *
     * @property fromMs the start of the time axis.
     * @property toMs the end of the time axis, after [fromMs].
     * @property points the network type changes, in time order, inside the axis.
     */
    data class Ladder(val fromMs: Long, val toMs: Long, val points: List<LadderPoint>) : StoryChart {
        init {
            require(toMs > fromMs) { "A chart axis must end after it starts" }
            require(points.isNotEmpty()) { "A ladder needs at least one point" }
        }
    }

    /** The incident has no network data in the bundle. */
    data object None : StoryChart
}

/** The number of findings of each strength. */
data class EvidenceWeights(val strong: Int, val medium: Int, val weak: Int) {
    /** The number of findings. */
    val total: Int get() = strong + medium + weak
}

/**
 * One action that NightJar took for an incident.
 *
 * @property featureId the protection feature code, for example `block_2g`.
 * @property outcome the outcome code, for example `applied`.
 * @property tsMs when the action happened.
 */
data class ActionSummary(val featureId: String, val outcome: String, val tsMs: Long)

/**
 * One incident of the summary.
 *
 * @property id the incident ID of the bundle.
 * @property kindKey the incident type key, for example `forced_2g`. Unknown keys are `other`.
 * @property verdict the verdict.
 * @property simIds the SIM IDs of the incident (the bundle's own numbers, not card numbers).
 * @property network the network of the incident.
 * @property openedMs when the incident opened.
 * @property endMs when it closed, or its last activity while it is open.
 * @property open true while the incident is open.
 * @property chart the incident chart.
 * @property evidence the findings by strength.
 * @property actions the actions, oldest first.
 */
data class IncidentSummary(
    val id: Long,
    val kindKey: String,
    val verdict: SummaryVerdict,
    val simIds: List<Long>,
    val network: NetworkLabel,
    val openedMs: Long,
    val endMs: Long,
    val open: Boolean,
    val chart: StoryChart,
    val evidence: EvidenceWeights,
    val actions: List<ActionSummary>,
)
