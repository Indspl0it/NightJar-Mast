package dev.nightjar.mast.ui.timeline.day

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.RangeTotals
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.DAY
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.DAY_START
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.HOUR
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.MINUTE
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.NOW
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.SIM0
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.SIM1
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.TODAY
import dev.nightjar.mast.ui.timeline.day.vm.LoadedRange
import dev.nightjar.mast.ui.timeline.day.vm.NetSpan
import dev.nightjar.mast.ui.timeline.day.vm.RowLevel
import dev.nightjar.mast.ui.timeline.day.vm.SimInfo
import dev.nightjar.mast.ui.timeline.day.vm.TileKind
import dev.nightjar.mast.ui.timeline.day.vm.TimelineContent
import dev.nightjar.mast.ui.timeline.day.vm.TimelineControls
import dev.nightjar.mast.ui.timeline.day.vm.TimelineFilter
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineScope
import dev.nightjar.mast.ui.timeline.day.vm.buildReady
import dev.nightjar.mast.ui.timeline.day.vm.checkOf
import dev.nightjar.mast.ui.timeline.day.vm.exportRangeOf
import dev.nightjar.mast.ui.timeline.day.vm.foldEvents
import dev.nightjar.mast.ui.timeline.day.vm.matches
import dev.nightjar.mast.ui.timeline.day.vm.mergedGaps
import dev.nightjar.mast.ui.timeline.day.vm.shareOf
import dev.nightjar.mast.ui.timeline.day.vm.stepAnchor
import dev.nightjar.mast.ui.timeline.day.vm.windowOf
import nightjar.contract.v1.NetType
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class TimelineBuilderTest {

    private fun ready(
        days: List<dev.nightjar.mast.core.api.read.TimelineDay>,
        range: TimelineRange = TimelineRange.DAY,
        filter: TimelineFilter = TimelineFilter.ALL,
        scope: TimelineScope = TimelineScope.NONE,
        summary: RangeSummary? = null,
        anchor: LocalDate = TODAY,
        changes: List<ChangeEntry> = emptyList(),
    ): TimelineContent.Ready {
        val window = windowOf(range, anchor, TODAY)
        val controls = TimelineControls(range, anchor, filter, scope)
        return buildReady(window, controls, LoadedRange(days, summary, changes = changes), ZoneOffset.UTC, NOW, TODAY)
    }

    // ---- changes from the journal and encryption ----

    @Test
    fun `changes from the journal are change rows and change ticks, and a change already in the day shows once`() {
        val fromDay = TimelineFixtures.nightJarChange(DAY_START + 9 * HOUR)
        val journalOnly = TimelineFixtures.nightJarChange(DAY_START + 10 * HOUR, featureId = "require_encryption").change!!
        val state = ready(
            listOf(TimelineFixtures.day(events = listOf(fromDay))),
            filter = TimelineFilter.CHANGES,
            changes = listOf(fromDay.change!!, journalOnly),
        )
        assertThat(state.rows.map { it.change?.featureId }).containsExactly("require_encryption", "block_2g").inOrder()
        assertThat(state.days.single().changesMs).containsExactly(DAY_START + 9 * HOUR, DAY_START + 10 * HOUR).inOrder()
    }

    @Test
    fun `not encrypted spans reach the day digest and the range total, and encryption is known only when seen`() {
        val off = TimeSpan(DAY_START + HOUR, DAY_START + HOUR + 5 * MINUTE)
        val seen = TimelineFixtures.fourG().copy(notEncrypted = listOf(off), encryptionSeen = true)
        val state = ready(listOf(TimelineFixtures.day(tracks = listOf(seen))))
        assertThat(state.days.single().notEncrypted[0]).containsExactly(off.startMs..off.endMs)
        assertThat(state.notEncryptedMs).isEqualTo(5 * MINUTE)
        assertThat(state.encryptionKnown).isTrue()

        val unknown = ready(listOf(TimelineFixtures.day()))
        assertThat(unknown.notEncryptedMs).isEqualTo(0L)
        assertThat(unknown.encryptionKnown).isFalse()

        // One SIM without the state: the range cannot say that both SIMs stayed encrypted.
        val half = ready(
            listOf(
                TimelineFixtures.day(
                    tracks = listOf(
                        TimelineFixtures.fourG().copy(encryptionSeen = true),
                        TimelineFixtures.fourG(sim = SIM1),
                    ),
                ),
            ),
        )
        assertThat(half.encryptionKnown).isFalse()
    }

    // ---- windows ----

    @Test
    fun `a day window is one day and the 7 day window ends on the anchor`() {
        val day = windowOf(TimelineRange.DAY, TODAY, TODAY)
        assertThat(day.from).isEqualTo(TODAY)
        assertThat(day.to).isEqualTo(TODAY)
        assertThat(day.canStepNext).isFalse()

        val week = windowOf(TimelineRange.WEEK, TODAY.minusDays(3), TODAY)
        assertThat(week.from).isEqualTo(TODAY.minusDays(9))
        assertThat(week.to).isEqualTo(TODAY.minusDays(3))
        assertThat(week.dayCount).isEqualTo(7)
        assertThat(week.canStepNext).isTrue()
    }

    @Test
    fun `the 30 day window is the calendar month and reads no day after today`() {
        val month = windowOf(TimelineRange.MONTH, TODAY, TODAY)
        assertThat(month.from).isEqualTo(LocalDate.of(2026, 11, 1))
        assertThat(month.to).isEqualTo(LocalDate.of(2026, 11, 30))
        assertThat(month.canStepNext).isFalse()
        assertThat(month.readDays(TODAY).last()).isEqualTo(TODAY)
        assertThat(month.readDays(TODAY)).hasSize(21)
    }

    @Test
    fun `a future anchor shows today and steps never pass today`() {
        assertThat(windowOf(TimelineRange.DAY, TODAY.plusDays(5), TODAY).to).isEqualTo(TODAY)
        assertThat(stepAnchor(TimelineRange.DAY, TODAY, TODAY, 1)).isEqualTo(TODAY)
        assertThat(stepAnchor(TimelineRange.WEEK, TODAY, TODAY, -1)).isEqualTo(TODAY.minusDays(7))
        assertThat(stepAnchor(TimelineRange.WEEK, TODAY.minusDays(3), TODAY, 1)).isEqualTo(TODAY)
        assertThat(stepAnchor(TimelineRange.MONTH, TODAY, TODAY, -1)).isEqualTo(LocalDate.of(2026, 10, 21))
    }

    @Test
    fun `the export range of a window starts at its first day and ends now or at its last day`() {
        val today = exportRangeOf(windowOf(TimelineRange.DAY, TODAY, TODAY), ZoneOffset.UTC, NOW)
        assertThat(today.fromMs).isEqualTo(DAY_START)
        assertThat(today.toMs).isEqualTo(NOW)

        val week = exportRangeOf(windowOf(TimelineRange.WEEK, TODAY.minusDays(7), TODAY), ZoneOffset.UTC, NOW)
        assertThat(week.fromMs).isEqualTo(DAY_START - 13 * DAY)
        assertThat(week.toMs).isEqualTo(DAY_START - 6 * DAY)

        // A clock that moved back before the window still gives a valid range: the whole days.
        val back = exportRangeOf(windowOf(TimelineRange.DAY, TODAY, TODAY), ZoneOffset.UTC, DAY_START - HOUR)
        assertThat(back.fromMs).isEqualTo(DAY_START)
        assertThat(back.toMs).isEqualTo(DAY_START + DAY)
    }

    // ---- time on network ----

    @Test
    fun `one SIM never counts more time than the window holds`() {
        val spans = listOf(
            NetSpan(DAY_START - 5 * HOUR, NOW + 5 * HOUR, NetType.NET_TYPE_LTE),
            // Overlaps the first span: the overlap counts once.
            NetSpan(DAY_START + HOUR, DAY_START + 3 * HOUR, NetType.NET_TYPE_NR_SA),
        )
        val share = shareOf(SimInfo(0, null), spans, DAY_START, NOW)
        val known = share.timeMs.values.sum()
        assertThat(known + share.unknownMs).isEqualTo(NOW - DAY_START)
        assertThat(known).isEqualTo(NOW - DAY_START)
        assertThat(share.timeMs[NetType.NET_TYPE_NR_SA]).isNull()
    }

    @Test
    fun `two SIMs each show their own time and a day never reads over 24 hours`() {
        val twoSims = TimelineFixtures.day(
            tracks = listOf(TimelineFixtures.fourG(SIM0, "Carrier A"), TimelineFixtures.fourG(SIM1, "Carrier B")),
        )
        val content = ready(listOf(twoSims))
        assertThat(content.shares).hasSize(2)
        content.shares.forEach { share ->
            assertThat(share.timeMs.values.sum()).isAtMost(DAY)
            assertThat(share.timeMs.values.sum() + share.unknownMs).isEqualTo(NOW - DAY_START)
        }
    }

    @Test
    fun `time without a known network type is unknown, not a network`() {
        val share = shareOf(
            SimInfo(0, null),
            listOf(NetSpan(DAY_START, DAY_START + HOUR, NetType.NET_TYPE_NONE)),
            DAY_START,
            DAY_START + 2 * HOUR,
        )
        assertThat(share.timeMs).isEmpty()
        assertThat(share.unknownMs).isEqualTo(2 * HOUR)
    }

    // ---- rows ----

    @Test
    fun `rows come newest first with repeats folded and a cell change folded by network`() {
        val day = TimelineFixtures.day(
            events = listOf(
                TimelineFixtures.incident(DAY_START + 700 * MINUTE, 2, Verdict.WORTH_A_LOOK),
                TimelineFixtures.incident(DAY_START + 842 * MINUTE, 1, Verdict.LIKELY_ATTACK),
                TimelineFixtures.incident(DAY_START + 843 * MINUTE, 1, Verdict.LIKELY_ATTACK),
                TimelineFixtures.cellChange(DAY_START + 100 * MINUTE),
                TimelineFixtures.cellChange(DAY_START + 110 * MINUTE),
                TimelineFixtures.cellChange(DAY_START + 120 * MINUTE),
            ),
        )
        val rows = ready(listOf(day)).rows
        assertThat(rows.map { it.kind }).containsExactly(
            TimelineEventKind.INCIDENT,
            TimelineEventKind.INCIDENT,
            TimelineEventKind.TOWER_CHANGE,
        ).inOrder()
        assertThat(rows[0].count).isEqualTo(2)
        assertThat(rows[0].level).isEqualTo(RowLevel.BAD)
        assertThat(rows[2].count).isEqualTo(3)
        assertThat(rows[2].startMs).isEqualTo(DAY_START + 100 * MINUTE)
        assertThat(rows[2].endMs).isEqualTo(DAY_START + 120 * MINUTE)
    }

    @Test
    fun `a fold does not cross a day, and an arrival or a NightJar change never folds`() {
        val yesterday = TODAY.minusDays(1)
        val events = listOf(
            TimelineFixtures.cellChange(TimelineFixtures.startOf(yesterday) + 23 * HOUR),
            TimelineFixtures.cellChange(DAY_START + HOUR),
            TimelineFixtures.nightJarChange(DAY_START + 2 * HOUR),
            TimelineFixtures.nightJarChange(DAY_START + 3 * HOUR),
            TimelineFixtures.arrival(DAY_START + 4 * HOUR),
            TimelineFixtures.arrival(DAY_START + 5 * HOUR),
        )
        val rows = foldEvents(events, ZoneOffset.UTC)
        assertThat(rows).hasSize(6)
        assertThat(rows.all { it.count == 1 }).isTrue()
    }

    @Test
    fun `row keys are unique`() {
        val events = (0 until 5).map { TimelineFixtures.nightJarChange(DAY_START + HOUR) }
        val rows = foldEvents(events, ZoneOffset.UTC)
        assertThat(rows.map { it.key }.toSet()).hasSize(5)
    }

    @Test
    fun `the list holds at most 200 rows and counts the rest`() {
        val events = (0 until 250).map { TimelineFixtures.nightJarChange(DAY_START + it * MINUTE) }
        val content = ready(listOf(TimelineFixtures.day(events = events)))
        assertThat(content.rows).hasSize(TimelineContent.MAX_ROWS)
        assertThat(content.hiddenRows).isEqualTo(50)
        // Newest first: the newest event is kept.
        assertThat(content.rows.first().endMs).isEqualTo(DAY_START + 249 * MINUTE)
    }

    // ---- gaps ----

    @Test
    fun `a gap over midnight is one row, with a row where watching starts again`() {
        val yesterday = TODAY.minusDays(1)
        val gapStart = DAY_START - 4 * HOUR
        val gapEnd = DAY_START + 2 * HOUR
        val days = listOf(
            TimelineFixtures.day(yesterday, blind = listOf(TimeSpan(gapStart, DAY_START))),
            TimelineFixtures.day(TODAY, blind = listOf(TimeSpan(DAY_START, gapEnd))),
        )
        val merged = mergedGaps(days, gapStart - HOUR, NOW)
        assertThat(merged).containsExactly(gapStart to gapEnd)

        val content = ready(days, range = TimelineRange.WEEK)
        val gapRows = content.rows.filter { it.kind == TimelineEventKind.GAP }
        assertThat(gapRows.map { it.gapResume }).containsExactly(true, false).inOrder()
        val gap = gapRows.last()
        assertThat(gap.endMs - gap.startMs).isEqualTo(6 * HOUR)
        assertThat(gap.gapOngoing).isFalse()
        assertThat(content.notWatchingMs).isEqualTo(6 * HOUR)
    }

    @Test
    fun `a gap that has not ended is ongoing and has no resume row`() {
        val content = ready(listOf(TimelineFixtures.day(blind = listOf(TimeSpan(NOW - 2 * HOUR, NOW)))))
        val gaps = content.rows.filter { it.kind == TimelineEventKind.GAP }
        assertThat(gaps).hasSize(1)
        assertThat(gaps.single().gapOngoing).isTrue()
    }

    @Test
    fun `a day that was never watched is not a quiet day`() {
        val blindAll = TimelineFixtures.day(tracks = emptyList(), blind = listOf(TimeSpan(DAY_START, NOW)))
        val content = ready(listOf(blindAll))
        assertThat(content.watched).isFalse()
        assertThat(content.notWatchingMs).isEqualTo(NOW - DAY_START)
        assertThat(content.sims).isEmpty()
    }

    @Test
    fun `a gap row shows only for all events and gaps, and not for a narrowed scope`() {
        val days = listOf(TimelineFixtures.day(blind = listOf(TimeSpan(DAY_START, DAY_START + HOUR))))
        assertThat(ready(days).rows).isNotEmpty()
        assertThat(ready(days, filter = TimelineFilter.GAPS).rows).isNotEmpty()
        assertThat(ready(days, filter = TimelineFilter.INCIDENTS).rows).isEmpty()
        assertThat(ready(days, scope = TimelineScope(incidentId = 1)).rows).isEmpty()
        assertThat(ready(days, scope = TimelineScope(cellKey = "lte:001-01:1:1")).rows).isEmpty()
    }

    // ---- filters and scope ----

    @Test
    fun `each filter keeps its own kind of event`() {
        val events = listOf(
            TimelineFixtures.incident(DAY_START + HOUR, 1, Verdict.LIKELY_ATTACK),
            TimelineFixtures.networkChange(DAY_START + 2 * HOUR, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE),
            TimelineFixtures.cellChange(DAY_START + 3 * HOUR),
            TimelineFixtures.nightJarChange(DAY_START + 4 * HOUR),
        )
        fun kinds(filter: TimelineFilter) =
            events.filter { matches(it, filter, TimelineScope.NONE) }.map { it.kind }
        assertThat(kinds(TimelineFilter.ALL)).hasSize(4)
        assertThat(kinds(TimelineFilter.INCIDENTS)).containsExactly(TimelineEventKind.INCIDENT)
        assertThat(kinds(TimelineFilter.NETWORK)).containsExactly(TimelineEventKind.NETWORK_CHANGE)
        assertThat(kinds(TimelineFilter.CELLS)).containsExactly(TimelineEventKind.TOWER_CHANGE)
        assertThat(kinds(TimelineFilter.CHANGES)).containsExactly(TimelineEventKind.NIGHTJAR_CHANGE)
        assertThat(kinds(TimelineFilter.GAPS)).isEmpty()
    }

    @Test
    fun `a scope narrows the list to one incident, SIM, cell or check`() {
        val one = TimelineFixtures.incident(DAY_START + HOUR, 1, Verdict.LIKELY_ATTACK, IncidentType.ENCRYPTION_OFF)
        val two = TimelineFixtures.incident(
            DAY_START + 2 * HOUR, 2, Verdict.WORTH_A_LOOK, IncidentType.SIM_ID_REQUESTED, sim = SIM1,
        )
        val cell = TimelineFixtures.cellChange(DAY_START + 3 * HOUR, TimelineFixtures.newCell, SIM1)
        val all = listOf(one, two, cell)
        fun keep(scope: TimelineScope) = all.filter { matches(it, TimelineFilter.ALL, scope) }

        assertThat(keep(TimelineScope(incidentId = 2))).containsExactly(two)
        assertThat(keep(TimelineScope(simSlot = 1))).containsExactly(two, cell)
        assertThat(keep(TimelineScope(cellKey = "gsm:001-01:1:2"))).containsExactly(cell)
        assertThat(keep(TimelineScope(checkId = CheckKind.ENCRYPTION.key))).containsExactly(one)
        assertThat(keep(TimelineScope(checkId = "unknown-check"))).isEmpty()
    }

    @Test
    fun `a SIM scope keeps one lane, its own marks and its own time`() {
        val days = listOf(
            TimelineFixtures.day(
                tracks = listOf(TimelineFixtures.fourG(SIM0), TimelineFixtures.fourG(SIM1)),
                events = listOf(
                    TimelineFixtures.incident(DAY_START + HOUR, 1, Verdict.LIKELY_ATTACK, sim = SIM0),
                    TimelineFixtures.incident(DAY_START + 2 * HOUR, 2, Verdict.WORTH_A_LOOK, sim = SIM1),
                ),
            ),
        )
        val content = ready(days, scope = TimelineScope(simSlot = 1))
        assertThat(content.sims.map { it.index }).containsExactly(1)
        assertThat(content.shares.map { it.sim.index }).containsExactly(1)
        assertThat(content.days.single().marks.map { it.simIndex }).containsExactly(1)
    }

    @Test
    fun `every incident type maps to a check family or to none`() {
        IncidentType.entries.forEach { checkOf(it) }
        assertThat(checkOf(IncidentType.FORCED_2G)).isEqualTo(CheckKind.NETWORK_TYPE)
        assertThat(checkOf(IncidentType.SERVICE_DROPPED)).isEqualTo(CheckKind.SERVICE)
        assertThat(checkOf(IncidentType.INFO_ONLY)).isNull()
        assertThat(checkOf(null)).isNull()
    }

    @Test
    fun `a day before the install day is marked not installed and a later day is not`() {
        val days = (2L downTo 0L).map { TimelineFixtures.day(day = TODAY.minusDays(it)) }
        val content = buildReady(
            windowOf(TimelineRange.WEEK, TODAY, TODAY),
            TimelineControls(TimelineRange.WEEK, TODAY, TimelineFilter.ALL, TimelineScope.NONE),
            LoadedRange(days, null, installedDay = TODAY.minusDays(1)),
            ZoneOffset.UTC, NOW, TODAY,
        )
        assertThat(content.days.filter { it.notInstalled }.map { it.day }).containsExactly(TODAY.minusDays(6), TODAY.minusDays(5), TODAY.minusDays(4), TODAY.minusDays(3), TODAY.minusDays(2))
    }

    // ---- tiles ----

    @Test
    fun `the day tiles count incidents, 2G time and new cells from the events`() {
        val tracks = listOf(
            TimelineFixtures.track(
                SIM0,
                "Test Net",
                Triple(DAY_START, DAY_START + 10 * HOUR, NetType.NET_TYPE_LTE),
                Triple(DAY_START + 10 * HOUR, DAY_START + 10 * HOUR + 2 * MINUTE, NetType.NET_TYPE_GSM),
                Triple(DAY_START + 10 * HOUR + 2 * MINUTE, NOW, NetType.NET_TYPE_LTE),
            ),
        )
        val events = listOf(
            TimelineFixtures.incident(DAY_START + 600 * MINUTE, 1, Verdict.LIKELY_ATTACK),
            TimelineFixtures.incident(DAY_START + 601 * MINUTE, 1, Verdict.LIKELY_ATTACK),
            TimelineFixtures.incident(DAY_START + 700 * MINUTE, 2, Verdict.INFO, IncidentType.INFO_ONLY),
            TimelineFixtures.cellChange(DAY_START + 601 * MINUTE, TimelineFixtures.newCell),
            TimelineFixtures.cellChange(DAY_START + 602 * MINUTE, TimelineFixtures.homeCell),
        )
        val tiles = ready(listOf(TimelineFixtures.day(tracks = tracks, events = events))).tiles.associateBy { it.kind }
        assertThat(tiles.getValue(TileKind.INCIDENTS).value).isEqualTo(1L)
        assertThat(tiles.getValue(TileKind.TWO_G).value).isEqualTo(2 * MINUTE)
        assertThat(tiles.getValue(TileKind.TWO_G).simIndex).isNull()
        assertThat(tiles.getValue(TileKind.NEW_CELLS).value).isEqualTo(1L)
        assertThat(tiles.getValue(TileKind.NOT_WATCHING).value).isEqualTo(0L)
    }

    @Test
    fun `with two SIMs the 2G tile shows the SIM with the most 2G time and names it`() {
        val twoG = TimelineFixtures.track(
            SIM1, "Carrier B", Triple(DAY_START, DAY_START + 5 * MINUTE, NetType.NET_TYPE_GSM),
            Triple(DAY_START + 5 * MINUTE, NOW, NetType.NET_TYPE_LTE),
        )
        val day = TimelineFixtures.day(tracks = listOf(TimelineFixtures.fourG(SIM0), twoG))
        val tile = ready(listOf(day)).tiles.first { it.kind == TileKind.TWO_G }
        assertThat(tile.value).isEqualTo(5 * MINUTE)
        assertThat(tile.simIndex).isEqualTo(1)
    }

    @Test
    fun `the 7 day tiles use the range summary and carry the totals before`() {
        val summary = RangeSummary(
            from = TODAY.minusDays(6),
            days = (0L..6L).map { RangeDay(TODAY.minusDays(6 - it), monitored = true) },
            totals = RangeTotals(incidents = 4, newCells = 9, blindMs = HOUR),
            previous = RangeTotals(
                incidents = 5,
                newCells = 7,
                timeOnNetwork = listOf(NetTypeTime(NetType.NET_TYPE_GSM, 3 * MINUTE)),
                blindMs = 2 * HOUR,
            ),
        )
        val content = ready(
            listOf(TimelineFixtures.day(blind = listOf(TimeSpan(DAY_START, DAY_START + HOUR)))),
            range = TimelineRange.WEEK,
            summary = summary,
        )
        val tiles = content.tiles.associateBy { it.kind }
        assertThat(tiles.getValue(TileKind.INCIDENTS).value).isEqualTo(4L)
        assertThat(tiles.getValue(TileKind.INCIDENTS).previous).isEqualTo(5L)
        assertThat(tiles.getValue(TileKind.NEW_CELLS).previous).isEqualTo(7L)
        assertThat(tiles.getValue(TileKind.TWO_G).previous).isEqualTo(3 * MINUTE)
        assertThat(tiles.getValue(TileKind.NOT_WATCHING).value).isEqualTo(HOUR)
        assertThat(tiles.getValue(TileKind.NOT_WATCHING).previous).isEqualTo(2 * HOUR)
    }

    @Test
    fun `a month holds one digest for each day and none has data after today`() {
        val content = ready(
            listOf(TimelineFixtures.day()),
            range = TimelineRange.MONTH,
        )
        assertThat(content.days).hasSize(30)
        assertThat(content.days.first().day).isEqualTo(LocalDate.of(2026, 11, 1))
        assertThat(content.days.last().spans).isEmpty()
        assertThat(content.days[20].spans).isNotEmpty()
    }
}
