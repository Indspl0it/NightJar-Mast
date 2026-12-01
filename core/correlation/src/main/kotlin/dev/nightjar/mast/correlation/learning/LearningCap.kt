package dev.nightjar.mast.correlation.learning

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.correlation.signal.ClassifiedFinding
import dev.nightjar.mast.correlation.signal.DescriptorLookup
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.util.concurrent.atomic.AtomicLong

/** Why a finding is capped. */
public enum class CapReason(public val key: String) {
    /** The baseline of the rate is still learning, or not known. */
    LEARNING("learning"),
    ;

    /** The marker on the finding, for example `capped=learning`. */
    public val marker: String
        get() = "capped=$key"
}

/**
 * A classified finding after the learning cap.
 *
 * A capped finding stays visible in the timeline as Info and never counts towards a verdict.
 *
 * @property classified the classified finding, unchanged.
 * @property cap why it is capped, or null when it is not.
 * @property learning the learning state of its baseline, or null for a finding that is not rate
 *   based.
 */
public data class LearningOutcome(
    public val classified: ClassifiedFinding,
    public val cap: CapReason?,
    public val learning: MetricLearning?,
) {
    /** True when the cap applies. */
    public val capped: Boolean
        get() = cap != null

    /** The severity the timeline shows: Info when capped, else the raw severity. */
    public val timelineSeverity: RawSeverity
        get() = if (capped) RawSeverity.INFO else classified.finding.rawSeverity

    /** True when the finding counts towards a verdict: not capped and not excluded. */
    public val countsForVerdict: Boolean
        get() = !capped && classified.exclusion == null

    /** The classified finding for verdict counting, or null when it must not count. */
    public val forVerdict: ClassifiedFinding?
        get() = if (countsForVerdict) classified else null
}

/**
 * Caps rate-based findings at Info while the baseline of their rate is learning.
 *
 * Only a finding with `rateBased = true` is capped; a finding from one event sequence or a
 * signature match is never capped, also while baselines learn. The metric of a rate finding is the
 * descriptor `metric` of its analyzer version, and its network is the network of its serving cell.
 * A rate finding whose metric or network is not known, or whose network has no baseline, is
 * capped: a rate that has no learned normal cannot raise a verdict.
 *
 * The learning state comes from [baselines], the baselines that the analyzers read, at the time a
 * rate finding arrives: the capper reads the baseline of the finding's SIM, network and metric and
 * gives it to [tracker], so the cap and the tracker's learning state follow the baseline engine
 * with no timer. The engine learns per baseline key, not per time bin, so the first bin that holds a
 * baseline gives the learning state of the key. With no [baselines], or when the read fails, every
 * rate finding stays capped.
 *
 * Thread-safe when [tracker], [descriptors] and [baselines] are.
 */
public class LearningCapper(
    private val tracker: LearningTracker,
    private val descriptors: DescriptorLookup,
    private val baselines: BaselineQuery? = null,
) {
    private val failedReads = AtomicLong(0L)

    /** The baseline reads that failed. Each one capped its finding. */
    public val baselineReadFailures: Long
        get() = failedReads.get()

    /** The outcome for [classified]. */
    public fun apply(classified: ClassifiedFinding): LearningOutcome {
        val finding = classified.finding
        if (!finding.rateBased) return LearningOutcome(classified, cap = null, learning = null)
        val metric = metricOf(finding)
        val plmn = plmnOf(finding)
        val learning = when {
            metric == null ->
                MetricLearning(learning = true, daysCollected = 0, daysRequired = LearningConfig.DEFAULT_DAYS_REQUIRED)
            // Unknown never reads safe: without the network it is not known which baseline the rate
            // was measured against, so the finding is capped and shows the days of that SIM.
            plmn == null -> tracker.learningOf(finding.sim, metric, plmn = null).copy(learning = true)
            // A failed read is not known: the finding is capped.
            !refresh(finding.sim, metric, plmn) -> tracker.learningOf(finding.sim, metric, plmn).copy(learning = true)
            else -> tracker.learningOf(finding.sim, metric, plmn)
        }
        return LearningOutcome(classified, if (learning.learning) CapReason.LEARNING else null, learning)
    }

    /** The outcomes of [findings], in the same order. */
    public fun applyAll(findings: List<ClassifiedFinding>): List<LearningOutcome> = findings.map(::apply)

    /**
     * Gives the current baseline of [metric] on [sim] and [plmn] to the tracker, or removes it from
     * the tracker when the engine holds none. Returns false when the read failed. With no
     * [baselines] the tracker keeps what it has and this returns true.
     */
    private fun refresh(sim: SimSlot, metric: String, plmn: String): Boolean {
        val query = baselines ?: return true
        val snapshot = try {
            keySnapshot(query, sim, metric, plmn)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            failedReads.incrementAndGet()
            return false
        }
        if (snapshot == null) tracker.forget(sim, metric, plmn) else tracker.update(listOf(snapshot))
        return true
    }

    /** The all-hours baseline of the key, else the first time bin that holds one, else null. */
    private fun keySnapshot(query: BaselineQuery, sim: SimSlot, metric: String, plmn: String): BaselineSnapshot? {
        query.snapshot(BaselineKey(sim, plmn, metric))?.let { return it }
        for (bin in 0 until MAX_BINS) {
            query.snapshot(BaselineKey(sim, plmn, metric, bin = bin))?.let { return it }
        }
        return null
    }

    private fun metricOf(finding: Finding): String? =
        descriptors.descriptorFor(finding.analyzerId, finding.analyzerVersion)
            ?.takeIf { it.version == finding.analyzerVersion }
            ?.metric
            ?.takeIf { it.isNotBlank() }

    /**
     * The network of the serving cell in the `001-01` form of the baseline engine, or null when the
     * cell is not known or its codes are not valid.
     */
    private fun plmnOf(finding: Finding): String? {
        val cell = finding.cellKey ?: return null
        return try {
            Plmn(cell.mcc, cell.mnc).toString()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        /** The most time bins a metric has: one per hour of the week. */
        const val MAX_BINS = 168
    }
}
