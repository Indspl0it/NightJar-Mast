package dev.nightjar.mast.correlation.rules

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.signal.Signal

/**
 * Which signals a rule applies to. Every condition that is set must hold. At least one is set.
 *
 * @property phenomenon the phenomenon of the signal, for example `cell.authenticity_fail`.
 * @property analyzerId the analyzer ID of at least one member of the signal.
 * @property reason the reason of at least one member of the signal. With [analyzerId], the same
 *   member must have both.
 */
public data class RuleMatch(
    public val phenomenon: String? = null,
    public val analyzerId: String? = null,
    public val reason: String? = null,
) {
    init {
        require(phenomenon != null || analyzerId != null || reason != null) { "A rule match needs a condition." }
    }

    /** True when [signal] meets every condition. */
    public fun matches(signal: Signal): Boolean {
        if (phenomenon != null && signal.phenomenon != phenomenon) return false
        if (analyzerId == null && reason == null) return true
        return signal.members.any { member ->
            (analyzerId == null || member.finding.analyzerId == analyzerId) &&
                (reason == null || member.finding.reason == reason)
        }
    }
}

/**
 * One correlation rule from `assets/correlation-rules/`.
 *
 * A rule only adds evidence weight. It can raise the class of a signal, attach the signal to an
 * incident type and give a strong signal more weight. It never lowers a class or a verdict: only
 * gates lower a verdict. A rule never touches a signal that does not count towards a verdict.
 *
 * @property id the rule ID, recorded in the mapping path of every signal it raises.
 * @property file the file name the rule came from, for error reports.
 * @property match which signals the rule applies to.
 * @property raiseTo the class the rule raises a matching signal to, or null.
 * @property incidentType the incident type the rule attaches a matching signal to, or null.
 * @property strongWeight how many strong signals a matching strong signal counts as, from 1 to
 *   [MAX_WEIGHT].
 */
public data class CorrelationRule(
    public val id: String,
    public val file: String,
    public val match: RuleMatch,
    public val raiseTo: SignalClass? = null,
    public val incidentType: IncidentType? = null,
    public val strongWeight: Int = 1,
) {
    init {
        require(ID.matches(id)) { "A rule ID is a lower-case word: $id" }
        require(strongWeight in 1..MAX_WEIGHT) { "A rule weight is from 1 to $MAX_WEIGHT: $strongWeight" }
        require(raiseTo != null || incidentType != null || strongWeight > 1) { "A rule needs an effect: $id" }
    }

    public companion object {
        public const val MAX_WEIGHT: Int = 3
        internal val ID = Regex("[a-z][a-z0-9_]{0,63}")
    }
}
