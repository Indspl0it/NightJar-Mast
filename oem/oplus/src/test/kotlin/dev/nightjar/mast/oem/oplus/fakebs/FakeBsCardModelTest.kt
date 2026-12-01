package dev.nightjar.mast.oem.oplus.fakebs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nightjar.contract.v1.NetType
import org.junit.Test

class FakeBsCardModelTest {
    private val utc = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-01T14:05:00Z").toEpochMilli()
    private val day = 24L * 60 * 60 * 1000

    private fun entry(
        id: Long,
        atMs: Long,
        sim: SimSlot? = SimSlot(0),
        netType: NetType? = NetType.NET_TYPE_GSM,
        // Synthetic test network 001-01. No real identifiers.
        cellKey: String? = "gsm:001-01:1:50117",
        arfcn: Int? = 62,
        pci: Int? = null,
    ) = FakeBsEntry(id, atMs, sim, netType, cellKey, arfcn, bsic = null, action = FakeBsAction.BLOCKED_BY_PHONE, pci = pci)

    private fun state(
        entries: List<FakeBsEntry>,
        live: LiveEntries = LiveEntries.AVAILABLE,
        unreadable: Int = 0,
        truncated: Boolean = false,
    ) = FakeBsListState(entries, live, unreadable, truncated)

    @Test
    fun anEmptyListGivesThirtyZeroDaysAndNoLatestTime() {
        val model = state(emptyList()).toCardModel(now, utc)

        assertThat(model.isEmpty).isTrue()
        assertThat(model.countInWindow).isEqualTo(0)
        assertThat(model.latestMs).isNull()
        assertThat(model.perDay).hasSize(FAKE_BS_WINDOW_DAYS)
        assertThat(model.perDay.sum()).isEqualTo(0)
        assertThat(model.lastDay).isEqualTo(LocalDate.of(2026, 12, 1))
        assertThat(model.firstDay).isEqualTo(LocalDate.of(2026, 11, 2))
    }

    @Test
    fun reportsAreCountedPerLocalDayOldestFirst() {
        val entries = listOf(
            entry(4, now - 1_000),
            entry(3, now - 2_000),
            entry(2, now - day),
            entry(1, now - 29 * day),
        )

        val model = state(entries).toCardModel(now, utc)

        assertThat(model.countInWindow).isEqualTo(4)
        assertThat(model.perDay.last()).isEqualTo(2)
        assertThat(model.perDay[FAKE_BS_WINDOW_DAYS - 2]).isEqualTo(1)
        assertThat(model.perDay.first()).isEqualTo(1)
        assertThat(model.latestMs).isEqualTo(now - 1_000)
    }

    @Test
    fun aReportBeforeTheWindowStaysInTheListAndOutOfTheCount() {
        val old = entry(1, now - 40 * day)

        val model = state(listOf(entry(2, now - 1_000), old)).toCardModel(now, utc)

        assertThat(model.countInWindow).isEqualTo(1)
        assertThat(model.lines.map { it.eventId }).containsExactly(2L, 1L).inOrder()
    }

    @Test
    fun aReportFromTheFutureCountsForToday() {
        val model = state(listOf(entry(1, now + 3 * day))).toCardModel(now, utc)

        assertThat(model.perDay.last()).isEqualTo(1)
        assertThat(model.countInWindow).isEqualTo(1)
    }

    @Test
    fun theDayFollowsTheTimeZone() {
        // 23:30 UTC on 30 November is 05:00 on 1 December in India: it counts for today there and for yesterday in UTC.
        val at = Instant.parse("2026-11-30T23:30:00Z").toEpochMilli()
        val india = ZoneId.of("Asia/Kolkata")

        val inUtc = state(listOf(entry(1, at))).toCardModel(now, utc)
        val inIndia = state(listOf(entry(1, at))).toCardModel(now, india)

        assertThat(inUtc.perDay.last()).isEqualTo(0)
        assertThat(inUtc.perDay[FAKE_BS_WINDOW_DAYS - 2]).isEqualTo(1)
        assertThat(inIndia.perDay.last()).isEqualTo(1)
    }

    @Test
    fun aLineKeepsTheSimNumberTheCellAndTheChannel() {
        val line = state(listOf(entry(1, now, sim = SimSlot(1)))).toCardModel(now, utc).lines.single()

        assertThat(line.simNumber).isEqualTo(2)
        assertThat(line.cellId).isEqualTo(50_117L)
        assertThat(line.arfcn).isEqualTo(62)
        assertThat(line.netType).isEqualTo(NetType.NET_TYPE_GSM)
    }

    @Test
    fun aReportWithNoSimAndNoCellIdentityGivesNotKnownParts() {
        val line = state(listOf(entry(1, now, sim = null, cellKey = null, arfcn = null, netType = null)))
            .toCardModel(now, utc).lines.single()

        assertThat(line.simNumber).isNull()
        assertThat(line.cellId).isNull()
        assertThat(line.arfcn).isNull()
        assertThat(line.netType).isNull()
    }

    @Test
    fun aLocalCellKeyGivesNoCellIdButTheChannelAndTheIdentityFromTheKey() {
        val line = state(listOf(entry(1, now, netType = NetType.NET_TYPE_LTE, cellKey = "lte:local:1300:312", arfcn = null)))
            .toCardModel(now, utc).lines.single()

        assertThat(line.cellId).isNull()
        assertThat(line.arfcn).isEqualTo(1_300)
        assertThat(line.pci).isEqualTo(312)
    }

    @Test
    fun theEntryValuesWinOverTheKeyValues() {
        val line = state(listOf(entry(1, now, netType = NetType.NET_TYPE_LTE, cellKey = "lte:local:1300:312", arfcn = 1_400, pci = 99)))
            .toCardModel(now, utc).lines.single()

        assertThat(line.arfcn).isEqualTo(1_400)
        assertThat(line.pci).isEqualTo(99)
    }

    @Test
    fun theDrawnLinesHaveABoundAndTheRestIsCounted() {
        val entries = List(FAKE_BS_MAX_DRAWN_ROWS + 10) { entry(it.toLong(), now - it) }

        val model = state(entries).toCardModel(now, utc)

        assertThat(model.lines).hasSize(FAKE_BS_MAX_DRAWN_ROWS + 10)
        assertThat(model.drawnLines).hasSize(FAKE_BS_MAX_DRAWN_ROWS)
        assertThat(model.notDrawn).isEqualTo(10)
        assertThat(state(emptyList()).toCardModel(now, utc).notDrawn).isEqualTo(0)
    }

    @Test
    fun theStateFlagsPassThrough() {
        val model = state(emptyList(), live = LiveEntries.UNKNOWN, unreadable = 3, truncated = true).toCardModel(now, utc)

        assertThat(model.live).isEqualTo(LiveEntries.UNKNOWN)
        assertThat(model.unreadable).isEqualTo(3)
        assertThat(model.truncated).isTrue()
    }
}
