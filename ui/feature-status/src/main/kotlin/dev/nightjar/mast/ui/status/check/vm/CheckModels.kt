package dev.nightjar.mast.ui.status.check.vm

import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.DetectorRow
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.UnavailableReason
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What the Check screen shows. */
sealed interface CheckUiState {
    /** The first read is not in yet. */
    data object Loading : CheckUiState

    /** There is no check detail source on this build. */
    data class Unavailable(val kind: CheckKind) : CheckUiState

    data class Ready(val model: CheckModel) : CheckUiState
}

/** The state word of the hero. */
enum class CheckHero {
    /** The check watches and found nothing. */
    CLEAR,

    /** An incident of this check is open or recent. */
    FLAGGED,

    /** No detector of this check can run on this phone. */
    NOT_VISIBLE,

    /** Every detector of this check is switched off. */
    OFF,
}

/** One detector row. The ID is the descriptor ID. The screen shows its title. */
data class DetectorLine(
    val id: String,
    val source: DetectorSource,
    val state: DetectorState,
    val reason: UnavailableReason?,
)

/** One incident row of the last 30 days. */
data class IncidentLine(
    val id: Long,
    val atMs: Long,
    val type: IncidentType,
    val verdict: Verdict,
    val sim: Int?,
)

/** The state of a protection that relates to the check. */
enum class RelatedState { ON, HELD, FAILED, PAUSED }

/** One related protection row. [title] and [summary] are descriptor references. [state] is null when nothing is applied. */
data class RelatedLine(
    val featureId: String,
    val title: StringRef?,
    val summary: StringRef?,
    val state: RelatedState?,
)

/**
 * The count of events per 3 hours for 7 days, oldest first, and the usual range of one bin.
 * [counts] has [BINS_PER_DAY] entries for each date. A bin with no data is null.
 */
data class RateModel(
    val sim: Int,
    val dates: List<LocalDate>,
    val counts: List<Int?>,
    val usualLow: Int,
    val usualHigh: Int,
) {
    companion object {
        const val BIN_HOURS: Int = 3
        const val BINS_PER_DAY: Int = 24 / BIN_HOURS
    }
}

/** A rate chart that is not drawn yet because the usual rate is still being learned. */
data class RateLearning(val sim: Int, val days: Int)

/** The mute state of a check. */
sealed interface MuteState {
    data object Off : MuteState

    data class Until(val untilMs: Long) : MuteState

    data object UntilUnmuted : MuteState
}

/** Everything the Check screen draws. */
data class CheckModel(
    val kind: CheckKind,
    val hero: CheckHero,
    val verdict: Verdict?,
    val runningCount: Int,
    val totalCount: Int,
    val running: List<DetectorLine>,
    val off: List<DetectorLine>,
    val unavailable: List<DetectorLine>,
    val incidents: List<IncidentLine>,
    val related: List<RelatedLine>,
    val rates: List<RateModel>,
    val learning: List<RateLearning>,
    val mute: MuteState,
    val canMute: Boolean,
) {
    /** How many unavailable detectors an installed LSPosed module would enable. */
    val lsposedEnables: Int get() = unavailable.count { it.reason == UnavailableReason.NEEDS_LSPOSED }
}

/** The pure rules of the Check screen. */
object CheckRules {
    /** The newest incidents shown. */
    const val MAX_INCIDENTS: Int = 20

    @Suppress("LongParameterList")
    fun model(
        detail: CheckDetail,
        incidents: List<Incident>,
        applied: List<AppliedRow>,
        titles: Map<String, Pair<StringRef?, StringRef?>>,
        rates: List<RateModel>,
        learning: List<RateLearning>,
        canMute: Boolean,
    ): CheckModel {
        val rows = detail.detectors
        val running = rows.filter { it.state == DetectorState.RUNNING }.map(::line)
        val off = rows.filter { it.state == DetectorState.OFF }.map(::line)
        val unavailable = rows.filter { it.state == DetectorState.NOT_AVAILABLE }.map(::line)
        val lines = incidents.sortedByDescending { it.startEpochMs }.take(MAX_INCIDENTS).map { incident ->
            IncidentLine(
                id = incident.id.value,
                atMs = incident.startEpochMs,
                type = incident.type,
                verdict = incident.verdict,
                sim = incident.sims.filter { !it.isDevice }.minByOrNull { it.index }?.let { it.index + 1 },
            )
        }
        return CheckModel(
            kind = detail.kind,
            hero = hero(detail),
            verdict = lines.map { it.verdict }.maxByOrNull { it.code },
            runningCount = running.size,
            totalCount = rows.size,
            running = running,
            off = off,
            unavailable = unavailable,
            incidents = lines,
            related = detail.relatedFeatureIds.map { id ->
                RelatedLine(
                    featureId = id,
                    title = titles[id]?.first,
                    summary = titles[id]?.second,
                    state = applied.filter { it.featureId == id }.maxByOrNull { stateRank(it.state) }
                        ?.let { relatedState(it.state) },
                )
            },
            rates = rates,
            learning = learning,
            mute = when {
                detail.mute == null -> MuteState.Off
                detail.mute?.untilMs == null -> MuteState.UntilUnmuted
                else -> MuteState.Until(detail.mute?.untilMs ?: 0L)
            },
            canMute = canMute,
        )
    }

    /**
     * The hero: flagged when the check reads flagged. Otherwise not visible when no detector can run, off
     * when every detector is switched off, and clear when at least one runs. A check with no detector rows
     * is not visible.
     */
    internal fun hero(detail: CheckDetail): CheckHero {
        if (detail.state == CheckState.FLAGGED) return CheckHero.FLAGGED
        val rows = detail.detectors
        return when {
            rows.isEmpty() -> CheckHero.NOT_VISIBLE
            rows.any { it.state == DetectorState.RUNNING } -> CheckHero.CLEAR
            rows.all { it.state == DetectorState.OFF } -> CheckHero.OFF
            else -> CheckHero.NOT_VISIBLE
        }
    }

    private fun line(row: DetectorRow) = DetectorLine(row.detectorId, row.source, row.state, row.unavailableReason)

    private fun stateRank(state: AppliedState): Int = when (state) {
        AppliedState.FAILED -> 3
        AppliedState.HELD -> 2
        AppliedState.PAUSED -> 1
        AppliedState.APPLIED -> 0
    }

    private fun relatedState(state: AppliedState): RelatedState = when (state) {
        AppliedState.APPLIED -> RelatedState.ON
        AppliedState.HELD -> RelatedState.HELD
        AppliedState.FAILED -> RelatedState.FAILED
        AppliedState.PAUSED -> RelatedState.PAUSED
    }

    /**
     * The rate bins of 7 local days ending today, from the hourly counts and the usual hourly bands. A bin
     * has no data when none of its hours was observed or when it starts after [nowMs]. The usual range is
     * the lowest and highest sum of the usual bands over one bin.
     */
    fun rate(sim: Int, baseline: IdentityRateBaseline, nowMs: Long, zone: ZoneId): RateModel {
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val dates = (DAYS - 1 downTo 0).map { today.minusDays(it.toLong()) }
        val observed = baseline.observed.associate { it.startMs to it.count }
        val counts = dates.flatMap { date ->
            (0 until RateModel.BINS_PER_DAY).map { bin ->
                val hours = (0 until RateModel.BIN_HOURS).map { bin * RateModel.BIN_HOURS + it }
                val starts = hours.map { hour -> date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli() }
                if (starts.first() > nowMs) {
                    null
                } else {
                    val seen = starts.mapNotNull { observed[it] }
                    if (seen.isEmpty()) null else seen.sum()
                }
            }
        }
        val byHour = baseline.normal.associate { it.hour to it.band }
        val sums = (0 until RateModel.BINS_PER_DAY).map { bin ->
            val bands = (0 until RateModel.BIN_HOURS).mapNotNull { byHour[bin * RateModel.BIN_HOURS + it] }
            bands.sumOf { it.low } to bands.sumOf { it.high }
        }
        return RateModel(
            sim = sim,
            dates = dates,
            counts = counts,
            usualLow = Math.floor(sums.minOfOrNull { it.first } ?: 0.0).toInt(),
            usualHigh = Math.ceil(sums.maxOfOrNull { it.second } ?: 0.0).toInt(),
        )
    }

    private const val DAYS = 7
}
