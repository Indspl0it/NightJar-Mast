package dev.nightjar.mast.correlation.signal

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.plugin.SimSlot

/** Where the signal class of a finding or a signal came from. Replay diffs use [key]. */
public enum class MappingSource(public val key: String) {
    /** The default of the raw severity: high is strong, low is medium, info is weak. */
    DEFAULT("default"),

    /** The analyzer descriptor sets the class for the reason, or for every reason (shorthand). */
    OVERRIDE("override"),

    /** A correlation rule raised the class. */
    RULE("rule"),

    /** The analyzer or the reason is not known, so the class is not known. */
    UNKNOWN("unknown"),
}

/**
 * One step of the mapping path of a signal: the source, the class it gave and a reference.
 *
 * The reference is data for the incident detail and for replay diffs. It is not user text.
 * Examples: `analyzer:cloned_cell@2/reason:clone_two_sites` for an override, `severity:high` for
 * a default, the rule ID for a rule.
 *
 * @property source where the class came from.
 * @property signalClass the class that this step gave.
 * @property ref the reference of this step.
 */
public data class MappingStep(
    public val source: MappingSource,
    public val signalClass: SignalClass,
    public val ref: String,
) {
    init {
        require(ref.isNotBlank()) { "A mapping step needs a reference." }
    }

    /** One stable line for replay diffs, for example `override strong analyzer:x@1/reason:y`. */
    public val line: String
        get() = "${source.key} ${signalClass.key} $ref"
}

/** Why a signal does not count towards a verdict. Unknown evidence never raises a verdict. */
public enum class Exclusion {
    /** No descriptor of that analyzer ID and version is known. */
    UNKNOWN_ANALYZER,

    /** The descriptor gives no signal class for the reason of the finding. */
    UNKNOWN_REASON,

    /** The group of the finding closed because the finding time is not known. */
    UNKNOWN_TIME,
}

/**
 * One finding with its signal class.
 *
 * @property finding the finding.
 * @property signalClass the class that [mapping] gave.
 * @property mapping how the class was found.
 * @property exclusion why the finding does not count towards a verdict, or null when it counts.
 */
public data class ClassifiedFinding(
    public val finding: Finding,
    public val signalClass: SignalClass,
    public val mapping: MappingStep,
    public val exclusion: Exclusion?,
) {
    init {
        require(signalClass == mapping.signalClass) {
            "The class ($signalClass) must be the class of the mapping step (${mapping.signalClass})."
        }
    }
}

/**
 * One signal: the findings that describe the same phenomenon on the same SIM slot at about the
 * same time, merged into one piece of evidence.
 *
 * @property sim the SIM slot of every member, or [SimSlot.DEVICE].
 * @property phenomenon the phenomenon of every member, for example `downgrade.to_geran`.
 * @property signalClass the highest class of all members, or a higher class that a rule gave.
 * @property incidentType the incident type of the member that set the class. On a tie the
 *   earliest such member wins.
 * @property members the kept members, in time order. At most the member limit of [MergeConfig].
 * @property memberCount all members, kept or not.
 * @property evidenceSeqs the joined evidence sequence numbers of all members, distinct and in
 *   ascending order. At most the evidence limit of [MergeConfig]: the lowest numbers are kept.
 * @property droppedEvidence the evidence references that the evidence limit did not keep.
 * @property mappingPath the distinct mapping steps of the members in time order, then the rule
 *   steps. At most the step limit of [MergeConfig] for the member steps.
 * @property droppedMappingSteps the distinct member steps that the step limit did not keep.
 * @property decidingStep the step that set [signalClass]. It is always kept, also when the step
 *   limit dropped it from [mappingPath].
 * @property firstNs the earliest member time, in nanoseconds of elapsed real time. Not trusted
 *   when [exclusion] is [Exclusion.UNKNOWN_TIME]: never show or store it as a date then.
 * @property lastNs the latest member time, on the same clock and with the same limit.
 * @property exclusion why the signal does not count towards a verdict, or null when it counts.
 *   Every member has the same exclusion, except that [Exclusion.UNKNOWN_TIME] covers members
 *   with any exclusion.
 */
public data class Signal(
    public val sim: SimSlot,
    public val phenomenon: String,
    public val signalClass: SignalClass,
    public val incidentType: IncidentType,
    public val members: List<ClassifiedFinding>,
    public val memberCount: Int,
    public val evidenceSeqs: List<Long>,
    public val droppedEvidence: Int,
    public val mappingPath: List<MappingStep>,
    public val droppedMappingSteps: Int,
    public val decidingStep: MappingStep,
    public val firstNs: Long,
    public val lastNs: Long,
    public val exclusion: Exclusion?,
) {
    init {
        require(phenomenon.isNotBlank()) { "A signal needs a phenomenon." }
        require(members.isNotEmpty()) { "A signal needs at least one member." }
        require(memberCount >= members.size) { "The member count ($memberCount) is less than the kept members." }
        require(droppedEvidence >= 0 && droppedMappingSteps >= 0) { "Drop counts cannot be negative." }
        require(lastNs >= firstNs) { "A signal cannot end ($lastNs) before it starts ($firstNs)." }
        require(decidingStep.signalClass == signalClass) {
            "The deciding step class (${decidingStep.signalClass}) must be the signal class ($signalClass)."
        }
    }

    /** True when the signal counts towards a verdict. Excluded signals never raise a verdict. */
    public val countsForVerdict: Boolean
        get() = exclusion == null

    /** The members that the member limit did not keep. */
    public val droppedMembers: Int
        get() = memberCount - members.size

    /**
     * Returns this signal with the class [to] that the correlation rule [ruleId] gives.
     *
     * A rule only raises. When [to] is not stronger than [signalClass], the signal is returned
     * unchanged. An excluded signal is never raised, because unknown evidence never raises a
     * verdict. Each raise makes the class strictly stronger, so a signal holds at most three rule
     * steps.
     */
    public fun raisedByRule(ruleId: String, to: SignalClass): Signal {
        require(ruleId.isNotBlank()) { "A rule step needs a rule ID." }
        if (exclusion != null || to.strength <= signalClass.strength) return this
        val step = MappingStep(MappingSource.RULE, to, ruleId)
        return copy(signalClass = to, mappingPath = mappingPath + step, decidingStep = step)
    }
}

/**
 * The independent signals of a set of signals, counted per class.
 *
 * Only signals that count towards a verdict take part. Signals of the same phenomenon on the same
 * SIM slot are repeats of one observation, so they count once, with their highest class.
 * Different phenomena count separately: that is independent corroboration.
 *
 * @property strong the independent strong signals.
 * @property medium the independent medium signals.
 * @property weak the independent weak signals.
 * @property corroboration the independent corroboration signals.
 * @property excluded the signals that do not count towards a verdict.
 */
public data class SignalSummary(
    public val strong: Int,
    public val medium: Int,
    public val weak: Int,
    public val corroboration: Int,
    public val excluded: Int,
) {
    public companion object {
        /** Counts the independent signals of [signals]. */
        public fun of(signals: List<Signal>): SignalSummary {
            val independent = independentSignals(signals)
            return SignalSummary(
                strong = independent.count { it.signalClass == SignalClass.STRONG },
                medium = independent.count { it.signalClass == SignalClass.MEDIUM },
                weak = independent.count { it.signalClass == SignalClass.WEAK },
                corroboration = independent.count { it.signalClass == SignalClass.CORROBORATION },
                excluded = signals.count { !it.countsForVerdict },
            )
        }
    }
}

/**
 * Returns one signal for each SIM slot and phenomenon among the signals that count towards a
 * verdict: the strongest, and on a tie the earliest. The result is in the order of [signals].
 */
public fun independentSignals(signals: List<Signal>): List<Signal> {
    // Keyed by SIM slot and phenomenon; the value is the index of the chosen signal. Indices, not
    // equality, so two equal signals still count once.
    val best = HashMap<Pair<Int, String>, Int>()
    signals.forEachIndexed { index, signal ->
        if (!signal.countsForVerdict) return@forEachIndexed
        val key = signal.sim.index to signal.phenomenon
        val current = best[key]?.let { signals[it] }
        val better = current == null ||
            signal.signalClass.strength > current.signalClass.strength ||
            (signal.signalClass.strength == current.signalClass.strength && signal.firstNs < current.firstNs)
        if (better) best[key] = index
    }
    return best.values.sorted().map { signals[it] }
}

/** The strength of a class: corroboration 0, weak 1, medium 2, strong 3. */
internal val SignalClass.strength: Int
    get() = when (this) {
        SignalClass.CORROBORATION -> 0
        SignalClass.WEAK -> 1
        SignalClass.MEDIUM -> 2
        SignalClass.STRONG -> 3
    }

/** Returns the weaker of [a] and [b], or [a] when they are equal. */
internal fun weaker(a: SignalClass, b: SignalClass): SignalClass = if (b.strength < a.strength) b else a
