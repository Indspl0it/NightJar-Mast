package dev.nightjar.mast.correlation.signal

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.group.CloseReason
import dev.nightjar.mast.correlation.group.FindingGroup
import dev.nightjar.mast.correlation.group.saturatingSub
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.util.IdentityHashMap
import java.util.TreeSet

/**
 * Windows and limits for [PhenomenonMerger].
 *
 * @property defaultWindowNs two findings of one phenomenon merge when the later one comes at most
 *   this long after the latest member of the signal. The edge is inclusive.
 * @property windowsByPhenomenon a longer or shorter window for some phenomena, in nanoseconds.
 *   By default a drop to 2G (`downgrade.to_geran`) merges for 10 min, so a drop to 2G that
 *   follows a redirect before security on the same SIM merges into the signal of the redirect.
 * @property maxMembersPerSignal the most members that one signal keeps. Later members still
 *   count for the class, the times and the evidence.
 * @property maxEvidencePerSignal the most evidence sequence numbers that one signal keeps.
 * @property maxMappingSteps the most distinct member mapping steps that one signal keeps.
 */
public data class MergeConfig(
    public val defaultWindowNs: Long = DEFAULT_WINDOW_NS,
    public val windowsByPhenomenon: Map<String, Long> = mapOf(DOWNGRADE_TO_GERAN to DOWNGRADE_WINDOW_NS),
    public val maxMembersPerSignal: Int = DEFAULT_MAX_MEMBERS,
    public val maxEvidencePerSignal: Int = DEFAULT_MAX_EVIDENCE,
    public val maxMappingSteps: Int = DEFAULT_MAX_MAPPING_STEPS,
) {
    init {
        require(defaultWindowNs > 0) { "The merge window must be positive: $defaultWindowNs" }
        windowsByPhenomenon.forEach { (phenomenon, window) ->
            require(phenomenon.isNotBlank()) { "A merge window needs a phenomenon." }
            require(window > 0) { "The merge window of $phenomenon must be positive: $window" }
        }
        require(maxMembersPerSignal >= 1) { "At least one member per signal must fit: $maxMembersPerSignal" }
        require(maxEvidencePerSignal >= 1) { "At least one evidence number per signal must fit: $maxEvidencePerSignal" }
        require(maxMappingSteps >= 1) { "At least one mapping step per signal must fit: $maxMappingSteps" }
    }

    /** Returns the merge window of [phenomenon]. */
    public fun windowFor(phenomenon: String): Long = windowsByPhenomenon[phenomenon] ?: defaultWindowNs

    public companion object {
        /** The phenomenon of a move to 2G. */
        public const val DOWNGRADE_TO_GERAN: String = "downgrade.to_geran"

        public const val NANOS_PER_SECOND: Long = 1_000_000_000L
        public const val DEFAULT_WINDOW_NS: Long = 60 * NANOS_PER_SECOND
        public const val DOWNGRADE_WINDOW_NS: Long = 10 * 60 * NANOS_PER_SECOND
        public const val DEFAULT_MAX_MEMBERS: Int = 64
        public const val DEFAULT_MAX_EVIDENCE: Int = 256
        public const val DEFAULT_MAX_MAPPING_STEPS: Int = 16
    }
}

/**
 * Merges findings that describe the same phenomenon into one signal.
 *
 * Rules:
 * - Two findings merge when they have the same SIM slot, the same phenomenon and the same
 *   exclusion, and the later one comes at most [MergeConfig.windowFor] after the latest member of
 *   the signal. So a run of findings with short gaps is one signal.
 * - Different SIM slots never merge. Device-wide findings ([SimSlot.DEVICE]) merge only with
 *   device-wide findings.
 * - A finding that does not count towards a verdict (unknown analyzer, unknown reason,
 *   unknown time) merges only with findings of the same exclusion. So it can never raise the
 *   class of a signal that counts.
 * - The merged class is the highest class of the members. The evidence lists are joined.
 * - One source event gives one signal: findings that name the same triggering event
 *   ([dev.nightjar.mast.core.api.model.detection.Finding.sourceEventSeq]) on the same SIM slot, of
 *   the same incident type and the same exclusion, merge into one signal at the highest class, also
 *   when their phenomena differ and also when their times are further apart than the window. The
 *   signal takes the phenomenon of its strongest member (the first in time order on a tie). Only
 *   the triggering event counts: findings that share only supporting evidence stay separate. A
 *   finding without a source event merges by phenomenon only.
 * - Other different phenomena never merge: they count separately, as independent corroboration.
 *
 * The input is sorted by time first (then by fixed tie-breaks), so the same findings in any order
 * give the same signals. The output is in order of first time, then SIM slot, phenomenon and
 * exclusion. The merger has no state, so it is safe to call from many threads.
 */
public class PhenomenonMerger(private val config: MergeConfig = MergeConfig()) {

    /**
     * Merges [findings] into signals.
     *
     * @param timeKnown false when the times of the findings are not known. Then every signal gets
     *   [Exclusion.UNKNOWN_TIME], also when a member has another exclusion, and never counts
     *   towards a verdict. Each member keeps its own exclusion.
     */
    public fun merge(findings: List<ClassifiedFinding>, timeKnown: Boolean = true): List<Signal> {
        if (findings.isEmpty()) return emptyList()
        val open = HashMap<MergeKey, SignalBuilder>()
        val done = ArrayList<SignalBuilder>()
        val sorted = findings.sortedWith(FINDING_ORDER)
        val sharedPhenomena = sharedSourcePhenomena(sorted, timeKnown)
        // The signal that holds the first finding of each source event. Later findings of the same
        // source event join it, also when it is no longer the open signal of its key.
        val sourceOwners = HashMap<SourceKey, SignalBuilder>()
        for (classified in sorted) {
            // An unknown time comes first: no signal of such findings may carry a trusted time.
            val exclusion = if (timeKnown) classified.exclusion else Exclusion.UNKNOWN_TIME
            val finding = classified.finding
            val source = sourceKeyOf(classified, exclusion)
            val owner = source?.let(sourceOwners::get)
            if (owner != null) {
                owner.add(classified, moveWindow = false)
                continue
            }
            val phenomenon = sharedPhenomena[classified] ?: finding.phenomenon
            val key = MergeKey(finding.sim, phenomenon, exclusion)
            val current = open[key]
            val target = if (current != null &&
                saturatingSub(finding.tsElapsedNs, current.lastNs) <= config.windowFor(phenomenon)
            ) {
                current.also { it.add(classified) }
            } else {
                if (current != null) done.add(current)
                SignalBuilder(key, classified, config).also { open[key] = it }
            }
            if (source != null) sourceOwners[source] = target
        }
        done.addAll(open.values)
        return done.map { it.build() }.sortedWith(SIGNAL_ORDER)
    }

    /**
     * Classifies the findings of [group] with [classifier] and merges them into signals.
     *
     * A group that closed with [CloseReason.UNKNOWN_TIME] gives only signals with
     * [Exclusion.UNKNOWN_TIME]: they never count towards a verdict and carry no trusted time.
     */
    public fun mergeGroup(group: FindingGroup, classifier: SignalClassifier): List<Signal> =
        merge(group.findings.map(classifier::classify), timeKnown = group.closeReason != CloseReason.UNKNOWN_TIME)

    /**
     * The phenomenon that each finding with a shared source event merges under: the phenomenon of
     * the strongest finding of that source event (the first in [FINDING_ORDER] on a tie). Findings
     * with no source event, or alone on theirs, are not in the map. Keys are compared by identity,
     * so two equal findings each keep their own entry and no deep hash is computed.
     */
    private fun sharedSourcePhenomena(
        sorted: List<ClassifiedFinding>,
        timeKnown: Boolean,
    ): Map<ClassifiedFinding, String> {
        val bySource = LinkedHashMap<SourceKey, MutableList<ClassifiedFinding>>()
        for (classified in sorted) {
            val exclusion = if (timeKnown) classified.exclusion else Exclusion.UNKNOWN_TIME
            val source = sourceKeyOf(classified, exclusion) ?: continue
            bySource.getOrPut(source) { ArrayList(2) }.add(classified)
        }
        val result = IdentityHashMap<ClassifiedFinding, String>()
        for (members in bySource.values) {
            if (members.size < 2) continue
            // Strictly stronger only, so on a tie the earliest member keeps the phenomenon.
            var strongest = members.first()
            for (member in members) {
                if (member.signalClass.strength > strongest.signalClass.strength) strongest = member
            }
            val phenomenon = strongest.finding.phenomenon
            members.forEach { result[it] = phenomenon }
        }
        return result
    }

    private fun sourceKeyOf(classified: ClassifiedFinding, exclusion: Exclusion?): SourceKey? {
        val finding = classified.finding
        val seq = finding.sourceEventSeq ?: return null
        return SourceKey(
            finding.sim,
            seq,
            finding.sourceEventSource,
            finding.sourceEventBackend,
            finding.incidentType,
            exclusion,
        )
    }

    private data class MergeKey(val sim: SimSlot, val phenomenon: String, val exclusion: Exclusion?)

    /**
     * One triggering event on one SIM slot, for one incident type and one exclusion. The event
     * number is unique only per backend and source, so both belong to the key.
     */
    private data class SourceKey(
        val sim: SimSlot,
        val sourceEventSeq: Long,
        val sourceEventSource: Int?,
        val sourceEventBackend: String?,
        val incidentType: IncidentType,
        val exclusion: Exclusion?,
    )

    private class SignalBuilder(val key: MergeKey, first: ClassifiedFinding, private val config: MergeConfig) {
        private val members = ArrayList<ClassifiedFinding>()
        private var memberCount = 0
        private val evidence = TreeSet<Long>()
        private var droppedEvidence = 0
        private val steps = LinkedHashSet<MappingStep>()
        private var droppedSteps = 0
        private var signalClass: SignalClass = first.signalClass
        private var incidentType: IncidentType = first.finding.incidentType
        private var decidingStep: MappingStep = first.mapping
        private val firstNs: Long = first.finding.tsElapsedNs
        var lastNs: Long = first.finding.tsElapsedNs
            private set

        init {
            add(first)
        }

        /**
         * Adds a member. [moveWindow] is false for a member that joins only through its source
         * event: it then keeps [lastNs], so a late finding of an old event cannot hold the
         * signal open for an independent event.
         */
        fun add(classified: ClassifiedFinding, moveWindow: Boolean = true) {
            // Members come in time order, so the latest time is the time of this member.
            if (moveWindow && classified.finding.tsElapsedNs > lastNs) lastNs = classified.finding.tsElapsedNs
            memberCount = memberCount.saturatingInc()
            if (members.size < config.maxMembersPerSignal) members.add(classified)
            if (classified.signalClass.strength > signalClass.strength) {
                // Strictly stronger only, so on a tie the earliest member keeps the class.
                signalClass = classified.signalClass
                incidentType = classified.finding.incidentType
                decidingStep = classified.mapping
            }
            if (classified.mapping !in steps) {
                if (steps.size < config.maxMappingSteps) steps.add(classified.mapping) else droppedSteps = droppedSteps.saturatingInc()
            }
            classified.finding.evidenceSeqs.forEach(::addEvidence)
        }

        /** Keeps the lowest distinct numbers up to the limit and counts the rest. */
        private fun addEvidence(seq: Long) {
            if (seq in evidence) return
            if (evidence.size < config.maxEvidencePerSignal) {
                evidence.add(seq)
                return
            }
            val highest = evidence.last()
            if (seq < highest) {
                evidence.remove(highest)
                evidence.add(seq)
            }
            droppedEvidence = droppedEvidence.saturatingInc()
        }

        fun build(): Signal = Signal(
            sim = key.sim,
            phenomenon = key.phenomenon,
            signalClass = signalClass,
            incidentType = incidentType,
            members = members.toList(),
            memberCount = memberCount,
            evidenceSeqs = evidence.toList(),
            droppedEvidence = droppedEvidence,
            mappingPath = steps.toList(),
            droppedMappingSteps = droppedSteps,
            decidingStep = decidingStep,
            firstNs = firstNs,
            lastNs = lastNs,
            exclusion = key.exclusion,
        )
    }

    private companion object {
        /**
         * Time first, then fixed tie-breaks down to the full text of the finding, so the order
         * never depends on the input order.
         */
        val FINDING_ORDER: Comparator<ClassifiedFinding> =
            compareBy<ClassifiedFinding> { it.finding.tsElapsedNs }
                .thenBy { it.finding.sim.index }
                .thenBy { it.finding.phenomenon }
                .thenByDescending { it.signalClass.strength }
                .thenBy { it.finding.analyzerId }
                .thenBy { it.finding.analyzerVersion }
                .thenBy { it.finding.reason }
                .thenBy { it.finding.tsEpochMs }
                .thenBy { it.finding.evidenceSeqs.joinToString(",") }
                .thenBy { it.toString() }

        val SIGNAL_ORDER: Comparator<Signal> =
            compareBy<Signal> { it.firstNs }
                .thenBy { it.sim.index }
                .thenBy { it.phenomenon }
                .thenBy { it.exclusion?.ordinal ?: -1 }
    }
}

private fun Int.saturatingInc(): Int = if (this == Int.MAX_VALUE) this else this + 1
