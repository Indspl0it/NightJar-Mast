package dev.nightjar.mast.ui.map.cell

import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.ui.map.tower.TowerUiState
import dev.nightjar.mast.ui.map.tower.TowerUseItem
import dev.nightjar.mast.ui.map.tower.TowerVerdict
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The number of days that the use strip shows. */
internal const val USE_DAYS = 14

/** A time of at most this long since the last use reads as "Now" (10 minutes). */
internal const val NOW_WINDOW_MS = 10L * 60_000L

/**
 * What the use strip and its figures show: the time on the cell for each of the last [USE_DAYS]
 * local days, oldest first. All SIMs count, so two SIMs on the cell at once count twice.
 *
 * @property firstDay The first day of the strip.
 * @property lastDay The last day of the strip (today).
 * @property perDayMs Time on the cell for each day, [USE_DAYS] values.
 * @property totalMs The sum of [perDayMs].
 * @property daysUsed How many days have time on the cell.
 * @property useCount How many uses the strip has in the window.
 */
internal data class CellUse(
    val firstDay: LocalDate,
    val lastDay: LocalDate,
    val perDayMs: List<Long>,
    val totalMs: Long,
    val daysUsed: Int,
    val useCount: Int,
) {
    val maxMs: Long
        get() = perDayMs.maxOrNull() ?: 0L

    val isEmpty: Boolean
        get() = totalMs <= 0L
}

/** The use of the cell over the last [USE_DAYS] local days of [zone], ending on the day of [TowerUiState.Ready.nowMs]. */
internal fun cellUse(state: TowerUiState.Ready, zone: ZoneId): CellUse = cellUse(state.uses, state.nowMs, zone)

internal fun cellUse(uses: List<TowerUseItem>, nowMs: Long, zone: ZoneId): CellUse {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val days = (USE_DAYS - 1 downTo 0).map { today.minusDays(it.toLong()) }
    val perDay = days.map { day -> uses.sumOf { overlapMs(it, day, zone) } }
    val start = days.first().atStartOfDay(zone).toInstant().toEpochMilli()
    return CellUse(
        firstDay = days.first(),
        lastDay = today,
        perDayMs = perDay,
        totalMs = perDay.sum(),
        daysUsed = perDay.count { it > 0L },
        useCount = uses.count { it.endMs >= start && it.endMs >= it.startMs },
    )
}

private fun overlapMs(use: TowerUseItem, date: LocalDate, zone: ZoneId): Long {
    val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return (minOf(end, use.endMs) - maxOf(start, use.startMs)).coerceAtLeast(0L)
}

/**
 * True when the screen says "Now": a SIM uses the cell now by the live serving cell. Without a live
 * state, true when the last use is so recent.
 */
internal fun TowerUiState.Ready.seenNow(): Boolean {
    servingSims?.let { return it.isNotEmpty() }
    val last = lastSeenMs ?: uses.maxOfOrNull { it.endMs } ?: return false
    return nowMs - last in 0..NOW_WINDOW_MS || last > nowMs
}

/** The last time the cell was seen: the record's time, or the end of the latest use. Null when not known. */
internal fun TowerUiState.Ready.lastSeen(): Long? = lastSeenMs ?: uses.maxOfOrNull { it.endMs }

/** The first time the cell was seen: the record's time, or the start of the earliest use. Null when not known. */
internal fun TowerUiState.Ready.firstSeen(): Long? = identifiers.firstSeenMs ?: uses.minOfOrNull { it.startMs }

/** The number of checks that passed, failed, and the number of stages. */
internal data class TrustCounts(val passed: Int, val failed: Int, val total: Int)

internal fun TowerUiState.Ready.trustCounts(): TrustCounts = TrustCounts(
    passed = checks.count { it.result == CheckResult.PASS },
    failed = checks.count { it.result == CheckResult.FAIL },
    total = checks.size,
)

/** The header of the screen. Every tone is neutral: the verdict word and the icon carry the state. */
internal enum class CellHeader(val icon: String) {
    KNOWN("verified"),
    NEW("add_circle"),
    UNTRUSTED("block"),
    SUSPECT("warning"),
    NOT_CHECKED("help"),
}

internal fun TowerUiState.Ready.header(): CellHeader = when (verdict) {
    TowerVerdict.TRUSTED -> CellHeader.KNOWN
    TowerVerdict.UNTRUSTED -> CellHeader.UNTRUSTED
    TowerVerdict.SUSPECT -> CellHeader.SUSPECT
    TowerVerdict.NEW -> CellHeader.NEW
    TowerVerdict.NOT_CHECKED -> CellHeader.NOT_CHECKED
}

/** The hex form of a cell ID, in upper case. */
internal fun hexOf(value: Long): String = java.lang.Long.toHexString(value).uppercase()
