package dev.nightjar.mast.core.api.model.detection

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import nightjar.contract.v1.CellKey

/**
 * The ID of one incident.
 *
 * @since apiLevel 1
 */
@JvmInline
public value class IncidentId(public val value: Long)

/**
 * What the user said about an incident.
 *
 * Storage uses [key], never the entry order. [NONE] has no key: it is stored as NULL.
 *
 * @since apiLevel 1
 */
public enum class UserVerdict(public val key: String?) {
    /** The user gave no feedback. */
    NONE(null),

    /** The user found the incident useful. */
    USEFUL("useful"),

    /** The user marked the incident as a false alarm. */
    FALSE_ALARM("false_alarm"),
    ;

    public companion object {
        /**
         * Returns the user verdict with this stored [key]. A null key gives [NONE]. An unknown key
         * gives null.
         */
        public fun fromKey(key: String?): UserVerdict? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One incident: findings that correlation folded together because they report the same event.
 *
 * @property id the incident ID.
 * @property type the incident type.
 * @property verdict the verdict after gates. This is the verdict that the user sees.
 * @property verdictBeforeGates the verdict before gates lowered it.
 * @property sims the SIM slots that the incident is about. A device-wide incident holds exactly
 *   [SimSlot.DEVICE]. Any other incident holds only real SIM slots. The set never mixes the two.
 * @property cells the cells that the incident involves.
 * @property startNs the time of the first finding, in nanoseconds of elapsed real time since the
 *   current boot. Use it only to order events within one boot. An incident that started in an
 *   earlier boot gets a value recomputed against the current boot, so the value can be negative.
 * @property endNs the time of the last finding, on the same clock as [startNs].
 * @property startEpochMs the wall-clock time of the first finding, in milliseconds since the Unix
 *   epoch. Storage and the user interface use this time.
 * @property endEpochMs the wall-clock time of the last finding, on the same clock as
 *   [startEpochMs]. The wall clock can jump, so this value is not checked against [startEpochMs].
 * @property open true while new findings can still fold into this incident.
 * @property foldCount the number of findings folded into this incident, including the first.
 * @property signals the findings of this incident.
 * @property gatesApplied the gates that changed the verdict.
 * @property actionsTaken the enforcement journal transactions that this incident started.
 * @property userVerdict what the user said about the incident.
 * @property reviewed true when the user opened the incident.
 *
 * @since apiLevel 1
 */
public data class Incident(
    public val id: IncidentId,
    public val type: IncidentType,
    public val verdict: Verdict,
    public val verdictBeforeGates: Verdict,
    public val sims: Set<SimSlot>,
    public val cells: List<CellKey>,
    public val startNs: Long,
    public val endNs: Long,
    public val startEpochMs: Long,
    public val endEpochMs: Long,
    public val open: Boolean,
    public val foldCount: Int,
    public val signals: List<Finding>,
    public val gatesApplied: Set<GateId>,
    public val actionsTaken: List<TxnId>,
    public val userVerdict: UserVerdict,
    public val reviewed: Boolean,
) {
    init {
        require(startEpochMs >= 0 && endEpochMs >= 0) {
            "Incident wall-clock times cannot be before the epoch: $startEpochMs, $endEpochMs"
        }
        require(endNs >= startNs) { "An incident cannot end ($endNs) before it starts ($startNs)." }
        require(sims.isNotEmpty()) { "An incident is about at least one SIM slot or the device." }
        require(sims == setOf(SimSlot.DEVICE) || sims.none { it.isDevice }) {
            "An incident is about the device alone or about real SIM slots only: $sims"
        }
        require(foldCount >= 1) { "An incident holds at least one fold: $foldCount" }
    }
}
