package dev.nightjar.mast.oem.oplus.fakebs

import dev.nightjar.mast.core.api.model.CellKeys
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/** The number of days that the card counts and charts, ending today. */
const val FAKE_BS_WINDOW_DAYS: Int = 30

/** The most report lines that an opened card draws. The rest are counted, not drawn. */
const val FAKE_BS_MAX_DRAWN_ROWS: Int = 50

/** The report lines that a card shows before the user asks for all of them. */
const val FAKE_BS_FIRST_ROWS: Int = 5

/**
 * Gives the list of blocked fake cells to the Health card, as state. The app binds it to the event
 * store. The flow reads once when it is collected and again after each change of the stored
 * events. It reads only. A read that fails ends the flow with the failure.
 */
fun interface FakeBsListFeed {
    /** The list state, newest report first. */
    fun states(): Flow<FakeBsListState>
}

/**
 * One report line of the card.
 *
 * @property eventId the event row ID.
 * @property atMs the report time, in UTC epoch milliseconds.
 * @property simNumber the SIM number as the user counts it (1 or 2), or null when the report names no SIM.
 * @property netType the network type, or null when not known.
 * @property cellId the cell ID from the global cell identity, or null when the report has none.
 * @property arfcn the channel number, or null when not known.
 * @property pci the physical cell identity, or null when not known.
 * @property bsic the 2G base station identity code, or null when not known.
 */
data class FakeBsReportLine(
    val eventId: Long,
    val atMs: Long,
    val simNumber: Int?,
    val netType: NetType?,
    val cellId: Long?,
    val arfcn: Int?,
    val pci: Int?,
    val bsic: Int?,
)

/**
 * What the card draws.
 *
 * @property countInWindow the reports in the last [FAKE_BS_WINDOW_DAYS] days.
 * @property latestMs the time of the newest stored report, or null when none is stored.
 * @property perDay the reports per local day, [FAKE_BS_WINDOW_DAYS] entries, oldest first.
 * @property firstDay the local day of the first entry of [perDay].
 * @property lastDay the local day of the last entry of [perDay] (today).
 * @property lines the stored reports, newest first.
 * @property unreadable the stored reports that could not be read. They are not in [lines].
 * @property truncated true when more stored reports exist than the list holds.
 * @property live whether new reports can arrive.
 */
data class FakeBsCardModel(
    val countInWindow: Int,
    val latestMs: Long?,
    val perDay: List<Int>,
    val firstDay: LocalDate,
    val lastDay: LocalDate,
    val lines: List<FakeBsReportLine>,
    val unreadable: Int,
    val truncated: Boolean,
    val live: LiveEntries,
) {
    /** True when no readable report is stored. */
    val isEmpty: Boolean get() = lines.isEmpty()

    /** The report lines that an opened card draws when the user asked for all of them. */
    val drawnLines: List<FakeBsReportLine> get() = lines.take(FAKE_BS_MAX_DRAWN_ROWS)

    /** The stored reports that an opened card does not draw, because of [FAKE_BS_MAX_DRAWN_ROWS]. */
    val notDrawn: Int get() = (lines.size - FAKE_BS_MAX_DRAWN_ROWS).coerceAtLeast(0)
}

/**
 * The card model of this list state, with the clock and the time zone given by the caller.
 *
 * A report from a day in the future (the clock jumped) counts for today. A report from before the
 * window stays in the list and is not in the count.
 */
fun FakeBsListState.toCardModel(nowMs: Long, zone: ZoneId): FakeBsCardModel {
    val lastDay = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val firstDay = lastDay.minusDays((FAKE_BS_WINDOW_DAYS - 1).toLong())
    val perDay = IntArray(FAKE_BS_WINDOW_DAYS)
    val lines = entries.map { entry ->
        val day = Instant.ofEpochMilli(entry.atMs).atZone(zone).toLocalDate()
        val index = ChronoUnit.DAYS.between(firstDay, day).coerceAtMost((FAKE_BS_WINDOW_DAYS - 1).toLong())
        if (index >= 0) perDay[index.toInt()]++
        entry.toLine()
    }
    return FakeBsCardModel(
        countInWindow = perDay.sum(),
        latestMs = lines.firstOrNull()?.atMs,
        perDay = perDay.toList(),
        firstDay = firstDay,
        lastDay = lastDay,
        lines = lines,
        unreadable = unreadable,
        truncated = truncated,
        live = live,
    )
}

private fun FakeBsEntry.toLine(): FakeBsReportLine {
    val key = cellKey?.let(CellKeys::toProto)
    val globalCellId = key?.takeIf { it.mcc.isNotEmpty() }?.cell_id
    return FakeBsReportLine(
        eventId = eventId,
        atMs = atMs,
        simNumber = sim?.let { it.index + 1 },
        netType = netType,
        cellId = globalCellId,
        arfcn = arfcn ?: key?.arfcn,
        pci = pci ?: key?.pci,
        bsic = bsic,
    )
}
