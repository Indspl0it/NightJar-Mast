package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.runtime.compile.Emission
import kotlinx.coroutines.CancellationException
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent

/**
 * One event that supports a finding.
 *
 * @property seq the event sequence number.
 * @property confidence the event confidence. An unknown confidence counts as low.
 */
data class EvidenceRef(val seq: Long, val confidence: Confidence) {
    companion object {
        /** The evidence reference of [event]. */
        fun of(event: NormalizedEvent): EvidenceRef = EvidenceRef(event.seq, event.confidence)
    }
}

/**
 * The verdict-model names of one finding reason.
 *
 * @property signalKey the signal key. Not blank.
 * @property phenomenon the observed behaviour, for example `downgrade.to_geran`. Not blank.
 * @property tags the behaviour tags that gates and the second SIM witness match on.
 */
data class FindingLabel(val signalKey: String, val phenomenon: String, val tags: List<String>) {
    init {
        require(signalKey.isNotBlank()) { "A finding label needs a signal key." }
        require(phenomenon.isNotBlank()) { "A finding label needs a phenomenon." }
    }
}

/**
 * Gives the verdict-model names of a finding reason. The analyzer descriptor has no fields for
 * them, so the correlation data gives them.
 */
fun interface FindingLabels {
    /** Returns the names of [reason] of [analyzerId], or null to use the names made from the IDs. */
    fun labelFor(analyzerId: String, reason: String): FindingLabel?

    companion object {
        /** The names made from the IDs: `<analyzer>.<reason>` for both, and no tags. */
        // An object, not a lambda: the lint opt-in check crashes on a lambda of this interface
        // inside its own companion.
        val FROM_IDS: FindingLabels = object : FindingLabels {
            override fun labelFor(analyzerId: String, reason: String): FindingLabel = fromIds(analyzerId, reason)
        }

        fun fromIds(analyzerId: String, reason: String): FindingLabel =
            FindingLabel("$analyzerId.$reason", "$analyzerId.$reason", emptyList())
    }
}

/**
 * What a finding is about, for the gate checks that need more than the SIM and the guard context.
 *
 * @property atElapsedNs the time of the finding.
 * @property tags the behaviour tags of the finding. The second SIM witness gate matches on them.
 * @property clusterKey the tower cluster of the finding, or [Finding.NO_CLUSTER].
 * @property reason the finding reason. The rule-based second SIM witness looks up its rule by it.
 *   Empty when not known.
 */
data class FindingSubject(val atElapsedNs: Long, val tags: List<String>, val clusterKey: String, val reason: String = "")

/**
 * Checks the context gates of a finding. The gate engine gives the real checks. A gate that is not
 * checked is left out of the result, so the finding never claims a check that did not happen.
 *
 * The finding factory calls the overload with the [FindingSubject]. A checker that needs only the
 * SIM and the guard context implements the short form.
 */
fun interface GateChecker {
    /** Returns the result of each gate of [gates] that could be checked for [sim] in [context]. */
    fun check(gates: List<GateId>, sim: SimSlot, context: GuardContext): List<GateResult>

    /**
     * Returns the result of each gate of [gates] that could be checked for a finding about
     * [subject]. The default ignores the subject.
     */
    fun check(gates: List<GateId>, sim: SimSlot, context: GuardContext, subject: FindingSubject): List<GateResult> =
        check(gates, sim, context)

    companion object {
        /** Checks no gate. */
        // An object, not a lambda: the lint opt-in check crashes on a lambda of this interface
        // inside its own companion.
        val NONE: GateChecker = object : GateChecker {
            override fun check(gates: List<GateId>, sim: SimSlot, context: GuardContext): List<GateResult> = emptyList()
        }
    }
}

/** Why a matcher emission did not become a finding. */
enum class EmissionDrop {
    /** The descriptor gives no incident type for the reason. */
    NO_INCIDENT_TYPE,

    /** No event supports the emission. */
    NO_EVIDENCE,
}

/** A finding, or why the emission did not become one. */
sealed interface FindingOutcome {
    /**
     * A finding.
     *
     * @property gateCheckFailed true when the gate checker threw. The finding then lists every
     *   gate of the reason as unknown, and the lane counts the failure.
     */
    data class Made(val finding: Finding, val gateCheckFailed: Boolean = false) : FindingOutcome

    data class Dropped(val why: EmissionDrop) : FindingOutcome
}

/**
 * Makes the finding record of a declarative analyzer from a matcher emission and its provenance.
 *
 * Every field is filled:
 * - The incident type and the signal class come from the descriptor `signals` for the reason.
 * - The signal key, the phenomenon and the tags come from [labels].
 * - The cell is the serving cell of a cell event, else the cell of the SIM context. The cluster key
 *   is the canonical cell key, or [Finding.NO_CLUSTER] when the cell is not known.
 * - The confidence is the lowest confidence of the evidence events, so a finding is never surer
 *   than its sources.
 * - The gates checked are the gates of the reason (`AnalyzerDescriptor.gatesFor`): the list of its
 *   signal entry when it has one, also an empty one, else the descriptor-wide list.
 * - The gate results come from [gates]. When the checker throws, every gate of the reason is
 *   listed with the explanation key [GATE_UNKNOWN_KEY].
 * - The source event is the current event of the step when the finding lists it as evidence, else
 *   unknown (a timer step, or a window that closes when an unrelated event arrives). The correlator
 *   counts findings that name one source event once.
 *
 * The factory has no state and is safe to call from many threads.
 */
class FindingFactory(
    private val labels: FindingLabels = FindingLabels.FROM_IDS,
    private val gates: GateChecker = GateChecker.NONE,
) {
    /**
     * Makes the finding of [emission].
     *
     * @param evidence the supporting events, oldest first. Duplicated sequence numbers count once.
     * @param event the current event, or null for a timer step.
     * @param cellKey the serving cell from the SIM context, or null.
     * @param tsElapsedNs the time of the finding.
     * @param tsEpochMs the wall-clock time of the finding. A negative value is held at 0.
     */
    fun make(
        descriptor: AnalyzerDescriptor,
        emission: Emission,
        sim: SimSlot,
        evidence: List<EvidenceRef>,
        event: NormalizedEvent?,
        cellKey: CellKey?,
        context: GuardContext,
        tsElapsedNs: Long,
        tsEpochMs: Long,
        rateBased: Boolean,
    ): FindingOutcome {
        val incidentType = descriptor.incidentTypeFor(emission.reason)
            ?: return FindingOutcome.Dropped(EmissionDrop.NO_INCIDENT_TYPE)
        val distinct = evidence.distinctBy { it.seq }
        if (distinct.isEmpty()) return FindingOutcome.Dropped(EmissionDrop.NO_EVIDENCE)
        val label = labelOf(descriptor.id, emission.reason)
        val cell = servingCellOf(event) ?: cellKey
        val clusterKey = cell?.let { CellKeys.fromProto(it) } ?: Finding.NO_CLUSTER
        val subject = FindingSubject(tsElapsedNs, label.tags, clusterKey, emission.reason)
        // The current event is the source event only when the finding lists it as evidence.
        val sourceEvent = event?.takeIf { sourceEventOf(it.seq, distinct.map { e -> e.seq }) != null }
        val gateCheck = gateResults(descriptor, emission.reason, sim, context, subject)
        val finding = Finding(
            analyzerId = descriptor.id,
            analyzerVersion = descriptor.version,
            sim = sim,
            rawSeverity = emission.severity,
            signalClass = descriptor.signalClassFor(emission.reason, emission.severity),
            incidentType = incidentType,
            reason = emission.reason,
            signalKey = label.signalKey,
            phenomenon = label.phenomenon,
            tags = label.tags,
            clusterKey = clusterKey,
            evidenceSeqs = distinct.map { it.seq },
            gatesEvaluated = gateCheck.results,
            rateBased = rateBased,
            confidence = lowestConfidence(distinct),
            cellKey = cell,
            tsElapsedNs = tsElapsedNs,
            tsEpochMs = tsEpochMs.coerceAtLeast(0L),
            sourceEventSeq = sourceEvent?.seq,
            sourceEventSource = sourceEvent?.let { it.source.value },
            sourceEventBackend = sourceEvent?.backend,
        )
        return FindingOutcome.Made(finding, gateCheck.failed)
    }

    /**
     * Checks a finding that a Kotlin analyzer made, with the same rules as a declarative finding.
     *
     * - The incident type and the signal class come from the descriptor for the finding reason
     *   and raw severity. A reason with no incident type drops the finding.
     * - The evidence is the distinct sequence numbers of the finding, in order. No evidence drops
     *   the finding.
     * - The gate results come from [gates], never from the analyzer.
     * - The analyzer ID and the version come from the descriptor. The SIM comes from the lane, except
     *   that a finding the analyzer labels [SimSlot.DEVICE] keeps that label: the analyzer gives it for
     *   a finding about a device-wide event (a modem restart, a modem client). The gates still use the
     *   lane SIM.
     *
     * The analyzer keeps its own reason, severity, names, cell, confidence and times. The source
     * event is the one the analyzer names, else the current event of the step ([event]), and only
     * when the finding lists that event as evidence. A timer step, or a window that closes when an
     * unrelated event arrives, leaves it unknown.
     */
    fun normalize(
        descriptor: AnalyzerDescriptor,
        finding: Finding,
        sim: SimSlot,
        context: GuardContext,
        event: NormalizedEvent? = null,
    ): FindingOutcome {
        val incidentType = descriptor.incidentTypeFor(finding.reason)
            ?: return FindingOutcome.Dropped(EmissionDrop.NO_INCIDENT_TYPE)
        val evidence = finding.evidenceSeqs.distinct()
        if (evidence.isEmpty()) return FindingOutcome.Dropped(EmissionDrop.NO_EVIDENCE)
        val subject = FindingSubject(finding.tsElapsedNs, finding.tags, finding.clusterKey, finding.reason)
        val gateCheck = gateResults(descriptor, finding.reason, sim, context, subject)
        val sourceSeq = sourceEventOf(finding.sourceEventSeq ?: event?.seq, evidence)
        // Take the event's own source and backend when the source event is that event. The event
        // number is unique only per backend and source, so they travel with it.
        val fromEvent = event?.takeIf { sourceSeq != null && it.seq == sourceSeq }
        val normalized = finding.copy(
            analyzerId = descriptor.id,
            analyzerVersion = descriptor.version,
            sim = if (finding.sim.isDevice) SimSlot.DEVICE else sim,
            signalClass = descriptor.signalClassFor(finding.reason, finding.rawSeverity),
            incidentType = incidentType,
            evidenceSeqs = evidence,
            gatesEvaluated = gateCheck.results,
            sourceEventSeq = sourceSeq,
            sourceEventSource = if (sourceSeq == null) null else fromEvent?.let { it.source.value } ?: finding.sourceEventSource,
            sourceEventBackend = if (sourceSeq == null) null else fromEvent?.backend ?: finding.sourceEventBackend,
        )
        return FindingOutcome.Made(normalized, gateCheck.failed)
    }

    /**
     * The source event of a finding: [candidate] only when the finding lists it as its own evidence,
     * else unknown. A finding that a window close makes when an unrelated event arrives lists the
     * events of its window, not the arriving one, so it never names that event as its trigger and
     * never merges with another detector's finding of that event.
     */
    private fun sourceEventOf(candidate: Long?, evidence: List<Long>): Long? =
        candidate?.takeIf { it in evidence }

    private class GateCheck(val results: List<GateResult>, val failed: Boolean)

    private fun labelOf(analyzerId: String, reason: String): FindingLabel = try {
        labels.labelFor(analyzerId, reason) ?: FindingLabels.fromIds(analyzerId, reason)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        FindingLabels.fromIds(analyzerId, reason)
    }

    // The gates of the reason: its own signal entry list when it has one (an empty list means
    // "never lowered"), else the descriptor-wide list.
    private fun gateResults(
        descriptor: AnalyzerDescriptor,
        reason: String,
        sim: SimSlot,
        context: GuardContext,
        subject: FindingSubject,
    ): GateCheck {
        val reasonGates = descriptor.gatesFor(reason).distinct()
        if (reasonGates.isEmpty()) return NO_GATES
        val results = try {
            gates.check(reasonGates, sim, context, subject)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Unknown never reads as "no gate held": every gate is marked unknown.
            val unknown = reasonGates.map { gate ->
                GateResult(gate, fired = false, explanationKey = GATE_UNKNOWN_KEY, evidence = GATE_UNKNOWN_EVIDENCE)
            }
            return GateCheck(unknown, failed = true)
        }
        // Only the gates of the reason, one result per gate, the first one wins.
        val wanted = reasonGates.toSet()
        return GateCheck(results.filter { it.id in wanted }.distinctBy { it.id }, failed = false)
    }

    companion object {
        private val NO_GATES = GateCheck(emptyList(), failed = false)

        /** The explanation key of a gate whose check threw: its result is not known. */
        const val GATE_UNKNOWN_KEY: String = "gate_unknown"

        /** The evidence of a gate whose check threw. */
        val GATE_UNKNOWN_EVIDENCE: Map<String, String> = mapOf("state" to "unknown")

        /** The cell of [event] when it is a serving cell event, else null. */
        fun servingCellOf(event: NormalizedEvent?): CellKey? {
            val observed = event?.cell_observed ?: return null
            return if (observed.serving) observed.cell else null
        }

        /** The lowest confidence of [evidence]. An unknown confidence counts as low. */
        fun lowestConfidence(evidence: List<EvidenceRef>): Confidence {
            var lowest = Confidence.CONFIDENCE_HIGH
            for (ref in evidence) {
                val known = if (ref.confidence == Confidence.CONFIDENCE_UNSPECIFIED) {
                    Confidence.CONFIDENCE_LOW
                } else {
                    ref.confidence
                }
                if (ActivationPlanner.rank(known) < ActivationPlanner.rank(lowest)) lowest = known
            }
            return lowest
        }
    }
}
