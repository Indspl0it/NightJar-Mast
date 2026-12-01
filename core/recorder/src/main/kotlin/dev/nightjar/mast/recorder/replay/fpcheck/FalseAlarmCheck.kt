package dev.nightjar.mast.recorder.replay.fpcheck

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.runner.ReplaySummary
import dev.nightjar.mast.recorder.replay.runner.SignalVerdictKey
import dev.nightjar.mast.recorder.replay.source.ReplayRange

/** The result of the false-alarm check for one signal on one SIM. */
enum class FalseAlarmResult {
    /** At most one Suspicious per week and no Threat. */
    PASS,

    /** More than one Suspicious per week, or at least one Threat. */
    FAIL,

    /** The replay is too short or its counts are not complete. Never read as a pass. */
    NOT_DECIDED,
}

/**
 * The false-alarm figures of one signal on one SIM over a replay.
 *
 * @property worthALook the incidents with the verdict Suspicious that this signal took part in.
 * @property likelyAttack the incidents with the verdict Threat that this signal took part in.
 * @property worthALookPerWeek [worthALook] per 7 days of replayed time.
 */
data class SignalSimRate(
    val signalKey: String,
    val sim: Int,
    val worthALook: Long,
    val likelyAttack: Long,
    val worthALookPerWeek: Double,
    val result: FalseAlarmResult,
)

/**
 * The result of one signal over all SIMs.
 *
 * @property days the whole days of replayed time.
 * @property worthALookPerWeek the highest weekly Suspicious rate over all SIMs.
 * @property likelyAttack the Threat incidents over all SIMs.
 */
data class SignalFalseAlarm(
    val signalKey: String,
    val days: Int,
    val worthALookPerWeek: Double,
    val likelyAttack: Long,
    val result: FalseAlarmResult,
)

/**
 * The false-alarm report of a replay.
 *
 * @property rates one row per signal and SIM, sorted by signal, then SIM.
 * @property signals one row per signal, sorted by signal.
 * @property complete false when the replay summary dropped counts, so a signal can have more
 *   incidents than the report shows. Then no row passes.
 */
data class FalseAlarmReport(
    val days: Int,
    val rates: List<SignalSimRate>,
    val signals: List<SignalFalseAlarm>,
    val complete: Boolean,
)

/**
 * The false-alarm check over a replay of recorded data. It reads the signal counts of the replay
 * summary (each incident counts once per signal and SIM, under the incident verdict).
 *
 * Rules:
 * - A signal passes on a SIM with at most [MAX_WORTH_A_LOOK_PER_WEEK] Suspicious per week and no
 *   Threat. Info incidents do not count.
 * - The check needs at least [MIN_DAYS] days of replayed time. A shorter replay decides nothing.
 * - A summary that dropped signal counts decides nothing for a signal that would pass; a fail stays
 *   a fail, because the shown counts are already too high.
 * - A signal over all SIMs passes only when it passes on every SIM it has a row for.
 * - [expectedSignals] adds rows with zero counts for signals that made no incident, so a quiet
 *   signal shows as passed, not as missing. A SIM range with no SIM selected uses the SIMs in the
 *   counts.
 */
object FalseAlarmCheck {
    /** The fewest days of replayed time for a decision. */
    const val MIN_DAYS: Int = 7

    /** The highest Suspicious rate per week per SIM that passes. */
    const val MAX_WORTH_A_LOOK_PER_WEEK: Double = 1.0

    /** The most expected signal keys the check takes. The summary bounds the counted ones. */
    const val MAX_EXPECTED_SIGNALS: Int = 1024

    private const val DAY_MS: Long = 86_400_000L
    private const val WEEK_DAYS: Double = 7.0

    /**
     * The report of a replay with [summary] over [range]. [expectedSignals] are the signal keys of
     * the replayed analyzers, so a signal without incidents still gets a row.
     */
    fun report(summary: ReplaySummary, range: ReplayRange, expectedSignals: Set<String> = emptySet()): FalseAlarmReport {
        val spanMs = range.toMs - range.fromMs
        val days = (spanMs / DAY_MS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val weeks = spanMs.toDouble() / DAY_MS / WEEK_DAYS
        val complete = summary.signalsDropped == 0L
        val counted = summary.signals.filterKeys { it.verdict != Verdict.INFO }
        val sims = (range.sims.ifEmpty { counted.keys.map { it.sim }.toSet() }).sorted()
        val expected = expectedSignals.asSequence().filter { it.isNotBlank() }.take(MAX_EXPECTED_SIGNALS)
        val signals = (counted.keys.map { it.signalKey } + expected).toSortedSet()

        val rates = signals.flatMap { signal ->
            sims.map { sim ->
                val wal = counted[key(signal, sim, Verdict.WORTH_A_LOOK)] ?: 0L
                val likely = counted[key(signal, sim, Verdict.LIKELY_ATTACK)] ?: 0L
                val perWeek = if (weeks > 0.0) wal / weeks else 0.0
                SignalSimRate(signal, sim, wal, likely, perWeek, decide(days, perWeek, likely, complete))
            }
        }
        val bySignal = rates.groupBy { it.signalKey }
        val perSignal = signals.map { signal ->
            val rows = bySignal[signal].orEmpty()
            val result = when {
                rows.isEmpty() -> decide(days, 0.0, 0L, complete)
                rows.any { it.result == FalseAlarmResult.FAIL } -> FalseAlarmResult.FAIL
                rows.all { it.result == FalseAlarmResult.PASS } -> FalseAlarmResult.PASS
                else -> FalseAlarmResult.NOT_DECIDED
            }
            SignalFalseAlarm(
                signalKey = signal,
                days = days,
                worthALookPerWeek = rows.maxOfOrNull { it.worthALookPerWeek } ?: 0.0,
                likelyAttack = rows.fold(0L) { sum, row -> saturatingAdd(sum, row.likelyAttack) },
                result = result,
            )
        }
        return FalseAlarmReport(days, rates, perSignal, complete)
    }

    private fun decide(days: Int, perWeek: Double, likely: Long, complete: Boolean): FalseAlarmResult = when {
        days < MIN_DAYS -> FalseAlarmResult.NOT_DECIDED
        likely > 0 || perWeek > MAX_WORTH_A_LOOK_PER_WEEK -> FalseAlarmResult.FAIL
        !complete -> FalseAlarmResult.NOT_DECIDED
        else -> FalseAlarmResult.PASS
    }

    private fun key(signal: String, sim: Int, verdict: Verdict) = SignalVerdictKey(signal, sim, verdict)

    private fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        return if (sum < 0) Long.MAX_VALUE else sum
    }
}
