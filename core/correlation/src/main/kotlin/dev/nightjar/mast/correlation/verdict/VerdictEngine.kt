package dev.nightjar.mast.correlation.verdict

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.rules.CorrelationRule
import dev.nightjar.mast.correlation.signal.ClassifiedFinding
import dev.nightjar.mast.correlation.signal.Signal

/**
 * One signal as the verdict engine sees it.
 *
 * @property signal the merged signal.
 * @property learningCapped true when the learning cap holds every member of the signal: the
 *   baseline of its rate is still learning. Such a signal never counts.
 * @property strongWeight how many strong signals this signal counts as when it is strong: 1, or
 *   the weight of the correlation rule that matches it (at most [CorrelationRule.MAX_WEIGHT]).
 */
public data class VerdictSignal(
    public val signal: Signal,
    public val learningCapped: Boolean = false,
    public val strongWeight: Int = 1,
) {
    init {
        require(strongWeight in 1..CorrelationRule.MAX_WEIGHT) { "A strong weight is from 1 to 3: $strongWeight" }
    }

    /** The member that stands for the signal: the first member with the signal class, else the first member. */
    public val decidingMember: ClassifiedFinding
        get() = signal.members.firstOrNull { it.signalClass == signal.signalClass } ?: signal.members.first()

    /**
     * The key that the signal counts under. A modem restart that carries a crash ID counts under
     * that ID, so the restart signal and the crash-on-a-cell signal of one crash count once. Every
     * other signal counts under the signal key of its deciding member.
     */
    public val countKey: String
        get() {
            val crash = signal.members.asSequence()
                .flatMap { it.finding.tags.asSequence() }
                .firstOrNull { it.startsWith(CRASH_ID_TAG_PREFIX) && it.length > CRASH_ID_TAG_PREFIX.length }
            return crash?.let { CRASH_KEY_PREFIX + it.removePrefix(CRASH_ID_TAG_PREFIX) }
                ?: decidingMember.finding.signalKey
        }

    /** The serving cell of the deciding member as a cell key, or null when it is not known. */
    public val cellKey: String?
        get() = decidingMember.finding.cellKey?.let { CellKeys.fromProto(it) }

    /** The behaviour tags of all kept members. */
    public val tags: Set<String>
        get() = signal.members.flatMapTo(LinkedHashSet()) { it.finding.tags }

    /**
     * The latest result of each gate over the kept members. Members are in time order, so a later
     * member replaces the result of an earlier one.
     */
    public val gateResults: Map<GateId, GateResult>
        get() {
            val results = LinkedHashMap<GateId, GateResult>()
            for (member in signal.members) for (result in member.finding.gatesEvaluated) results[result.id] = result
            return results
        }

    /** Why the signal does not count, or null when it counts. */
    public fun exclusion(): VerdictExclusion? = when {
        learningCapped -> VerdictExclusion.LEARNING
        signal.exclusion == null -> null
        else -> VerdictExclusion.UNKNOWN_EVIDENCE
    }

    public companion object {
        /** The tag that carries the crash ID of a modem restart, for example `crash_id:17`. */
        public const val CRASH_ID_TAG_PREFIX: String = "crash_id:"

        private const val CRASH_KEY_PREFIX = "crash:"
    }
}

/** Why a signal does not count towards the verdict. */
public enum class VerdictExclusion {
    /** The baseline of the rate is still learning. */
    LEARNING,

    /** The analyzer, the reason or the time of the signal is not known. */
    UNKNOWN_EVIDENCE,
}

/**
 * One distinct counted signal: the strongest signal of one count key.
 *
 * @property key the count key.
 * @property signalClass the class it counts with: strong, medium or weak.
 * @property cellKey the serving cell, or null.
 * @property tags the behaviour tags.
 * @property gateResults the latest result of each gate.
 * @property source the signal it comes from.
 * @property strongWeight how many strong signals it counts as when it is strong.
 */
public data class CountedSignal(
    public val key: String,
    public val signalClass: SignalClass,
    public val cellKey: String?,
    public val tags: Set<String>,
    public val gateResults: Map<GateId, GateResult>,
    public val source: VerdictSignal,
    public val strongWeight: Int = 1,
)

/**
 * One gate of an incident, fired or not.
 *
 * @property gate the gate.
 * @property fired true when the gate fired.
 * @property applicable true when the gate covers every strong and medium counted signal.
 * @property explanationKey the explanation key of its latest result, or null when no signal holds
 *   a result (the state came from a gate change only).
 */
public data class GateOutcome(
    public val gate: GateId,
    public val fired: Boolean,
    public val applicable: Boolean,
    public val explanationKey: String?,
)

/**
 * The verdict of one incident.
 *
 * @property verdict the verdict after gates.
 * @property verdictBeforeGates the verdict of the rule table.
 * @property counted the distinct counted signals, in input order.
 * @property excluded the signals that do not count, with the reason.
 * @property gates every evaluated gate, ordered by gate ID.
 * @property lowered true when an applicable gate fired and lowered the verdict.
 */
public data class VerdictResult(
    public val verdict: Verdict,
    public val verdictBeforeGates: Verdict,
    public val counted: List<CountedSignal>,
    public val excluded: List<Pair<VerdictSignal, VerdictExclusion>>,
    public val gates: List<GateOutcome>,
    public val lowered: Boolean,
) {
    /** The strong counted signals. */
    public val strong: Int get() = counted.count { it.signalClass == SignalClass.STRONG }

    /** The medium counted signals. */
    public val medium: Int get() = counted.count { it.signalClass == SignalClass.MEDIUM }

    /** The weak counted signals. */
    public val weak: Int get() = counted.count { it.signalClass == SignalClass.WEAK }

    /** The gates that fired. Each one is a "Could it be harmless?" line. */
    public val harmlessGates: List<GateId> get() = gates.filter { it.fired }.map { it.gate }
}

/**
 * The verdict rule table and the gate step.
 *
 * Counting:
 * - Only signals that count take part: not learning, and not of unknown evidence.
 * - Each count key counts once, with its strongest class; on a tie the earliest signal wins.
 * - Strong, medium and weak signals count. A corroboration signal never counts on its own.
 * - A weak signal is on the same tower as a strong or medium signal when both have the same known
 *   cell key.
 *
 * Rule table, in this order (S, M and W are the counts of distinct counted signals):
 * 1. Threat: S ≥ 2, or S ≥ 1 and M ≥ 1, or a strong signal with 2 or more weak signals on
 *    its tower.
 * 2. Suspicious: S = 1, or M ≥ 2, or a medium signal with 1 or more weak signals on its tower.
 * 3. Info only otherwise. Weak signals alone are always Info only.
 *
 * Gates: a gate is applicable when every strong and medium counted signal evaluated it (the
 * analyzer descriptors list a gate only for the signals in its scope) and, for the 2G gate, every
 * one of them has the `downgrade` tag. When at least one applicable gate fired, the verdict drops
 * exactly one step. It never drops more and never rises. A gate state from [evaluate] replaces the
 * results that the findings hold for that gate, so a gate change re-evaluates the incident.
 *
 * The engine has no state and is safe to call from many threads. [VerdictTracker] adds the rule
 * that the verdict of an open incident only rises.
 */
public object VerdictEngine {
    /** The tag of a downgrade signal, the only scope of the 2G gate. */
    public const val DOWNGRADE_TAG: String = "downgrade"

    /**
     * The verdict of [signals].
     *
     * @param gateStates the current state of gates, which replaces the recorded results.
     */
    public fun evaluate(
        signals: List<VerdictSignal>,
        gateStates: Map<GateId, Boolean> = emptyMap(),
    ): VerdictResult {
        val excluded = ArrayList<Pair<VerdictSignal, VerdictExclusion>>()
        val best = LinkedHashMap<String, VerdictSignal>()
        for (candidate in signals) {
            val exclusion = candidate.exclusion()
            if (exclusion != null) {
                excluded += candidate to exclusion
                continue
            }
            if (candidate.signal.signalClass !in COUNTED_CLASSES) continue
            val key = candidate.countKey
            val current = best[key]
            if (current == null || stronger(candidate, current)) best[key] = candidate
        }
        val counted = best.map { (key, source) ->
            CountedSignal(
                key = key,
                signalClass = source.signal.signalClass,
                cellKey = source.cellKey,
                tags = source.tags,
                gateResults = source.gateResults,
                source = source,
                strongWeight = source.strongWeight,
            )
        }
        val beforeGates = ruleVerdict(counted)
        val gates = gateOutcomes(counted, gateStates)
        val lower = beforeGates != Verdict.INFO && gates.any { it.fired && it.applicable }
        val verdict = if (lower) oneStepLower(beforeGates) else beforeGates
        return VerdictResult(verdict, beforeGates, counted, excluded, gates, lowered = lower)
    }

    /** The rule-table verdict of [counted], before gates. */
    public fun ruleVerdict(counted: List<CountedSignal>): Verdict {
        val strong = counted.filter { it.signalClass == SignalClass.STRONG }
        val medium = counted.filter { it.signalClass == SignalClass.MEDIUM }
        val weak = counted.filter { it.signalClass == SignalClass.WEAK }
        // A strong signal that a correlation rule weights counts as that many strong signals.
        val strongCount = strong.sumOf { it.strongWeight.coerceIn(1, CorrelationRule.MAX_WEIGHT) }
        fun weakOnTowerOf(anchor: CountedSignal): Int {
            val cell = anchor.cellKey ?: return 0
            return weak.count { it.cellKey == cell }
        }
        return when {
            strongCount >= 2 -> Verdict.LIKELY_ATTACK
            strong.isNotEmpty() && medium.isNotEmpty() -> Verdict.LIKELY_ATTACK
            strong.any { weakOnTowerOf(it) >= 2 } -> Verdict.LIKELY_ATTACK
            strongCount == 1 -> Verdict.WORTH_A_LOOK
            medium.size >= 2 -> Verdict.WORTH_A_LOOK
            medium.any { weakOnTowerOf(it) >= 1 } -> Verdict.WORTH_A_LOOK
            else -> Verdict.INFO
        }
    }

    /** The verdict one step lower: Threat to Suspicious to Info only. Info stays Info. */
    public fun oneStepLower(verdict: Verdict): Verdict = when (verdict) {
        Verdict.LIKELY_ATTACK -> Verdict.WORTH_A_LOOK
        Verdict.WORTH_A_LOOK, Verdict.INFO -> Verdict.INFO
    }

    private fun gateOutcomes(counted: List<CountedSignal>, gateStates: Map<GateId, Boolean>): List<GateOutcome> {
        val anchors = counted.filter { it.signalClass == SignalClass.STRONG || it.signalClass == SignalClass.MEDIUM }
        val gateIds = LinkedHashSet<GateId>()
        counted.forEach { gateIds += it.gateResults.keys }
        gateIds += gateStates.keys
        return gateIds.sortedBy { it.id }.map { gate ->
            val results = counted.mapNotNull { it.gateResults[gate] }
            val fired = gateStates[gate] ?: results.any { it.fired }
            val covers = anchors.isNotEmpty() && anchors.all { anchor ->
                gate in anchor.gateResults && (gate != GateId.TWO_G_NORMAL_HERE || DOWNGRADE_TAG in anchor.tags)
            }
            GateOutcome(
                gate = gate,
                fired = fired,
                applicable = covers,
                explanationKey = results.lastOrNull()?.explanationKey,
            )
        }
    }

    /** True when [candidate] wins over [current] for one count key: stronger, or as strong and earlier. */
    private fun stronger(candidate: VerdictSignal, current: VerdictSignal): Boolean {
        val a = rank(candidate.signal.signalClass)
        val b = rank(current.signal.signalClass)
        return a > b || (a == b && candidate.signal.firstNs < current.signal.firstNs)
    }

    private fun rank(signalClass: SignalClass): Int = when (signalClass) {
        SignalClass.CORROBORATION -> 0
        SignalClass.WEAK -> 1
        SignalClass.MEDIUM -> 2
        SignalClass.STRONG -> 3
    }

    private val COUNTED_CLASSES = setOf(SignalClass.STRONG, SignalClass.MEDIUM, SignalClass.WEAK)
}

/**
 * The verdict of one open incident over time. Re-evaluate it on every new signal and on every
 * gate change.
 *
 * Within an open incident the verdict only rises: a result lower than the highest verdict so far
 * keeps that verdict. A gate that stops firing gives back the verdict that the gate had lowered,
 * because that is a rise. The verdict before gates rises in the same way.
 *
 * The verdict and its evidence always come from one evaluation: the tracker keeps the whole
 * result (counted signals, gates, lowered) of the evaluation that set the held verdict. A later
 * evaluation replaces it only when [replaces] says so. So "Threat" never shows with
 * `lowered = true`, or with only the signals of a "Suspicious" evaluation.
 *
 * Not thread-safe; the caller keeps it under its own lock.
 */
public class VerdictTracker {
    private var held: VerdictResult? = null

    /** The highest verdict so far, or null before the first evaluation. */
    public val current: Verdict? get() = held?.verdict

    /** The result of the evaluation that set the held verdict, or null before the first evaluation. */
    public val evidence: VerdictResult? get() = held

    /** Evaluates [signals] with [gateStates] and applies the rising rule. */
    public fun update(signals: List<VerdictSignal>, gateStates: Map<GateId, Boolean> = emptyMap()): VerdictResult {
        val result = VerdictEngine.evaluate(signals, gateStates)
        val previous = held
        val replace = previous == null ||
            replaces(result.verdict, result.verdictBeforeGates, previous.verdict, previous.verdictBeforeGates)
        if (!replace && previous != null) return previous
        // The verdict before gates is never lower than the verdict itself.
        val kept = if (result.verdictBeforeGates.code < result.verdict.code) {
            result.copy(verdictBeforeGates = result.verdict)
        } else {
            result
        }
        held = kept
        return kept
    }

    public companion object {
        /**
         * True when a new evaluation ([verdict], [beforeGates]) replaces the held one ([heldVerdict],
         * [heldBeforeGates]): its verdict is higher, or the same with a verdict before gates that is
         * not lower. On a tie the new evaluation wins, so the evidence stays as fresh as possible
         * while the verdict and the verdict before gates never go down.
         */
        public fun replaces(
            verdict: Verdict,
            beforeGates: Verdict,
            heldVerdict: Verdict,
            heldBeforeGates: Verdict,
        ): Boolean =
            verdict.code > heldVerdict.code ||
                (verdict.code == heldVerdict.code && beforeGates.code >= heldBeforeGates.code)
    }
}
