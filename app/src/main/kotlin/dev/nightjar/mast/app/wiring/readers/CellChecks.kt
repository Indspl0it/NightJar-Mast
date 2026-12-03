package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.store.NeighbourEvidence
import kotlin.math.abs
import kotlin.math.roundToInt
import nightjar.contract.v1.NetType

/**
 * The trust checks of the cell screen, as pure functions of stored facts. Pure, for tests.
 *
 * A check says [CheckResult.PASS] or [CheckResult.FAIL] only on a measured value. Missing input is
 * [CheckResult.NOT_CHECKED]. A value that this phone cannot show at all is [CheckResult.UNAVAILABLE].
 * Neither of these two counts as a failure.
 */
internal object CellChecks {
    /**
     * Allowed gap between the distance from the timing advance and the distance from the phone fix to
     * the position in the cell data, before any other allowance. The cell data is crowd-sourced, so a
     * position can be some hundred metres off, and a cell has sectors with their own antennas.
     */
    const val DISTANCE_BASE_TOLERANCE_M: Int = 500

    /** The range that is assumed for a position in the cell data that gives none. */
    const val DEFAULT_DATABASE_RANGE_M: Int = 1_000

    /** A fix with a worse accuracy than this counts as this accuracy, so a bad fix cannot hide a mismatch. */
    const val MAX_FIX_ACCURACY_M: Int = 1_000

    /** The timing advance is whole steps, and the phone is somewhere inside a step: this many steps of slack. */
    const val TIMING_STEPS_SLACK: Int = 2

    /** The inputs of [distance]. A null value is not known. */
    data class DistanceInput(
        val netType: NetType?,
        val timingAdvance: Int?,
        val databaseLat: Double?,
        val databaseLon: Double?,
        val databaseRangeM: Int?,
        val fixLat: Double?,
        val fixLon: Double?,
        val fixAccuracyM: Double?,
    )

    /**
     * The result of [distance].
     *
     * @property measuredM The distance from the timing advance, or null when the radio gave no usable one.
     * @property claimedM The distance from the phone fix to the position in the cell data, or null when
     *   the phone has no fix or the cell data has no position of the cell.
     */
    data class DistanceResult(val measuredM: Int?, val claimedM: Int?, val result: CheckResult)

    /**
     * The distance check: does the distance that the signal timing gives match the distance from the
     * phone to the cell position in the downloaded cell data?
     *
     * It passes when the two distances differ by at most [toleranceM], and fails when they differ by
     * more. Without a usable timing advance, a position in the cell data, or a phone fix, it is
     * [CheckResult.NOT_CHECKED]: a missing value never fails the check.
     */
    fun distance(input: DistanceInput): DistanceResult {
        val measured = CellPlacement.rawTimingDistanceM(input.netType, input.timingAdvance)
        val claimed = claimedDistanceM(input)
        if (measured == null || claimed == null) return DistanceResult(measured, claimed, CheckResult.NOT_CHECKED)
        val tolerance = toleranceM(input.netType, input.databaseRangeM, input.fixAccuracyM)
        val result = if (abs(measured - claimed) <= tolerance) CheckResult.PASS else CheckResult.FAIL
        return DistanceResult(measured, claimed, result)
    }

    /** The distance from the fix to the cell data position, or null when either is missing or not a valid position. */
    fun claimedDistanceM(input: DistanceInput): Int? {
        val dbLat = input.databaseLat ?: return null
        val dbLon = input.databaseLon ?: return null
        val fixLat = input.fixLat ?: return null
        val fixLon = input.fixLon ?: return null
        if (!CellPlacement.valid(dbLat, dbLon) || !CellPlacement.valid(fixLat, fixLon)) return null
        return CellPlacement.distanceM(fixLat, fixLon, dbLat, dbLon).roundToInt()
    }

    /**
     * The allowed gap in metres: [DISTANCE_BASE_TOLERANCE_M], plus the range of the cell data position
     * ([DEFAULT_DATABASE_RANGE_M] when it gives none), plus the accuracy of the fix (at most
     * [MAX_FIX_ACCURACY_M]), plus [TIMING_STEPS_SLACK] steps of the timing advance of [netType]. The
     * values are conservative on purpose: the check must fail only on a clear mismatch.
     */
    fun toleranceM(netType: NetType?, databaseRangeM: Int?, fixAccuracyM: Double?): Int {
        val range = databaseRangeM?.takeIf { it >= 0 } ?: DEFAULT_DATABASE_RANGE_M
        val accuracy = fixAccuracyM?.takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(MAX_FIX_ACCURACY_M.toDouble()) ?: 0.0
        val step = CellPlacement.timingStepM(netType) ?: 0.0
        return (DISTANCE_BASE_TOLERANCE_M + range + accuracy + TIMING_STEPS_SLACK * step).roundToInt()
    }

    /**
     * Seen before: [CheckResult.PASS] when the phone saw the cell before [startOfTodayMs], else
     * [CheckResult.FIRST_SEEN_TODAY] (neutral: the cell is new, which is no fault). Without any time
     * of the first sighting, [CheckResult.NOT_CHECKED].
     */
    fun seenBefore(firstSeenMs: Long?, startOfTodayMs: Long): CheckResult = when {
        firstSeenMs == null -> CheckResult.NOT_CHECKED
        firstSeenMs < startOfTodayMs -> CheckResult.PASS
        else -> CheckResult.FIRST_SEEN_TODAY
    }

    /**
     * Neighbours: does the cell advertise neighbour cells?
     *
     * - An advertised list (system information, from modem logs) decides: more than 0 neighbours is a
     *   pass, an empty list is a fail.
     * - Else a stored measurement report of the cell that lists at least one neighbour is a pass. A
     *   report only shows that the phone measured neighbours, never that the cell has none, so an
     *   empty or missing report is never a fail.
     * - Else [CheckResult.NOT_CHECKED].
     */
    fun neighbours(evidence: NeighbourEvidence): CheckResult {
        val advertised = evidence.advertisedCount
        if (advertised != null) return if (advertised > 0) CheckResult.PASS else CheckResult.FAIL
        val reported = evidence.reportedCount
        return if (reported != null && reported > 0) CheckResult.PASS else CheckResult.NOT_CHECKED
    }

    /**
     * The number of neighbour cells that the phone saw with the cell: the largest stored measurement
     * report ([NeighbourEvidence.reportedCount]). Android's cell info and the modem logs both store a
     * report for each neighbour they list, so when [servingSampled] (the phone stored samples of the
     * cell in the same time) and no report is stored, the phone saw 0 neighbours. Null when neither
     * is stored.
     */
    fun neighbourCount(evidence: NeighbourEvidence, servingSampled: Boolean): Int? =
        evidence.reportedCount ?: if (servingSampled) 0 else null

    /**
     * Encryption: [CheckResult.FAIL] when a Suspicious or Threat incident names the cell for a
     * connection without encryption. Else, on 5G, [CheckResult.UNAVAILABLE]: the cipher of a 5G
     * connection shows only in modem logs, which Android does not give. On any other network type
     * [CheckResult.NOT_CHECKED].
     */
    fun encryption(netType: NetType?, failedByIncident: Boolean): CheckResult = when {
        failedByIncident -> CheckResult.FAIL
        netType == NetType.NET_TYPE_NR_SA || netType == NetType.NET_TYPE_NR_NSA -> CheckResult.UNAVAILABLE
        else -> CheckResult.NOT_CHECKED
    }
}
