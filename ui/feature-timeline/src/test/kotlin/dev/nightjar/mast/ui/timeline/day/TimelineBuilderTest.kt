package dev.nightjar.mast.ui.timeline.day

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.InfoFold
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.RangeTotals
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.dal.api.plugin.SimSlot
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
        category: IncidentCategory? = null,
        folds: List<InfoFold>? = null,
    ): TimelineContent.Ready {
        val window = windowOf(range, anchor, TODAY)
        val controls = TimelineControls(range, anchor, filter, scope, category)
        val loaded = LoadedRange(days, summary, changes = changes, infoFolds = folds)
        return buildReady(window, controls, loaded, ZoneOffset.UTC, NOW, TODAY)
    }

    private fun fold(
        type: IncidentType = IncidentType.SIM_ID_REQUESTED,
        day: LocalDate = TODAY,
        count: Int = 1,
        sims: Set<SimSlot> = setOf(SIM0),
        firstMs: Long = TimelineFixtures.startOf(day) + 9 * HOUR,
        lastMs: Long = firstMs,
        ids: List<Long> = emptyList(),
    ) = InfoFold(day, type, sims, count, firstMs, lastMs, ids.map { IncidentId(it) })

    // ---- changes from the journal and encryption ----

    @Test
    fun `changes from the journal are change ticks, a tile count and Phone rows, and a change already in the day counts once`() {
        val fromDay = TimelineFixtures.nightJarChange(DAY_START + 9 * HOUR)
        val journalOnly = TimelineFixtures.nightJarChange(DAY_START + 10 * HOUR, featureId = "require_encryption").change!!
        val state = ready(
            listOf(TimelineFixtures.day(events = listOf(fromDay))),
            changes = listOf(fromDay.change!!, journalOnly),
        )
        assertThat(state.rows.map { it.kind }).containsExactly(
            TimelineEventKind.NIGHTJAR_CHANGE,
            TimelineEventKind.NIGHTJAR_CHANGE,
        )
        assertThat(state.counts.all).isEqualTo(2)
        assertThat(state.counts.alerts).isEqualTo(0)
        assertThat(state.counts.categories.getValue(IncidentCategory.PHONE)).isEqualTo(2)
        assertThat(state.tiles.first { it.kind == TileKind.NIGHTJAR_CHANGES }.value).isEqualTo(2L)
        assertThat(state.days.single().changesMs).containsExactly(DAY_START + 9 * HOUR, DAY_START + 10 * HOUR).inOrder()
    }

    @Test
    fun `a modem restart is a device row that counts under Phone, does not fold and is not an alert`() {
        val first = TimelineEvent(atMs = DAY_START + 9 * HOUR, kind = TimelineEventKind.MODEM_RESTART, sim = SimSlot.DEVICE)
        val second = first.copy(atMs = DAY_START + 9 * HOUR + 60_000L)
        val state = ready(listOf(TimelineFixtures.day(events = listOf(first, second))))
        assertThat(state.rows.map { it.kind }).containsExactly(
            TimelineEventKind.MODEM_RESTART,
            TimelineEventKind.MODEM_RESTART,
        )
        assertThat(state.rows.map { it.count }).containsExactly(1, 1)
        assertThat(state.counts.all).isEqualTo(2)
        assertThat(state.counts.alerts).isEqualTo(0)
        assertThat(state.counts.categories.getValue(IncidentCategory.PHONE)).isEqualTo(2)
        assertThat(state.counts.categories[IncidentCategory.NETWORK] ?: 0).isEqualTo(0)
    }

    @Test
    fun `service losses of one SIM fold into one Network row for the day and are not alerts`() {
        val losses = (0 until 3).map {
            TimelineEvent(atMs = DAY_START + (9 + it) * HOUR, kind = TimelineEventKind.SERVICE_LOST, sim = SIM0)
        }
        val state = ready(listOf(TimelineFixtures.day(events = losses)))
        assertThat(state.rows.map { it.kind }).containsExactly(TimelineEventKind.SERVICE_LOST)
        assertThat(state.rows.single().count).isEqualTo(3)
        assertThat(state.counts.alerts).isEqualTo(0)
        assertThat(state.counts.categories.getValue(IncidentCategory.NETWORK)).isEqualTo(1)
    }

    @Test
    fun `the route values network, cells and changes have no chip and give the All filter`() {
        assertThat(TimelineFilter.fromRoute("network")).isEqualTo(TimelineFilter.ALL)
        assertThat(TimelineFilter.fromRoute("cells")).isEqualTo(TimelineFilter.ALL)
        assertThat(TimelineFilter.fromRoute("changes")).isEqualTo(TimelineFilter.ALL)
        assertThat(TimelineFilter.fromRoute("gaps")).isEqualTo(TimelineFilter.ALL)
        assertThat(TimelineFilter.fromRoute("incidents")).isEqualTo(TimelineFilter.INCIDENTS)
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
        assertThat(known).isEqualTo(NOW - DAY_START)
        assertThat(share.timeMs[NetType.NET_TYPE_NR_SA]).isNull()
    }

    @Test
    fun `two SIMs each show their own time and a day never reads over 24 hours`() {
        val twoSims = TimelineFixtures.day(
            tracks = listOf(TimelineFixtures.fourG(SIM0, "Airtel"), TimelineFixtures.fourG(SIM1, "Jio")),
        )
        val content = ready(listOf(twoSims))
        assertThat(content.shares).hasSize(2)
        content.shares.forEach { share ->
            assertThat(share.timeMs.values.sum()).isAtMost(DAY)
        }
    }

    @Test
    fun `time without a known network type is not counted as a network`() {
        val share = shareOf(
            SimInfo(0, null),
            listOf(NetSpan(DAY_START, DAY_START + HOUR, NetType.NET_TYPE_NONE)),
            DAY_START,
            DAY_START + 2 * HOUR,
        )
        assertThat(share.timeMs).isEmpty()
    }

    // ---- rows ----

    @Test
    fun `rows come newest first with repeats folded, and cell changes are not rows`() {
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
        val content = ready(listOf(day))
        val rows = content.rows
        assertThat(rows.map { it.kind }).containsExactly(
            TimelineEventKind.INCIDENT,
            TimelineEventKind.INCIDENT,
        ).inOrder()
        assertThat(rows[0].count).isEqualTo(2)
        assertThat(rows[0].level).isEqualTo(RowLevel.BAD)
        // The cell changes stay in the digest for the lane and the chart, and are not counted as rows.
        assertThat(content.days.single().cellChangesMs.getValue(0)).hasSize(3)
        assertThat(content.counts.all).isEqualTo(2)
    }

    @Test
    fun `network changes and NightJar changes are rows under All, a cell visit that is not new is not, and only the incident is an alert`() {
        val day = TimelineFixtures.day(
            events = listOf(
                TimelineFixtures.incident(DAY_START + HOUR, 1, Verdict.LIKELY_ATTACK),
                TimelineFixtures.networkChange(DAY_START + 2 * HOUR, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE),
                TimelineFixtures.cellChange(DAY_START + 3 * HOUR),
                TimelineFixtures.nightJarChange(DAY_START + 4 * HOUR),
            ),
        )
        val content = ready(listOf(day))
        assertThat(content.rows.map { it.kind }).containsExactly(
            TimelineEventKind.NIGHTJAR_CHANGE,
            TimelineEventKind.NETWORK_CHANGE,
            TimelineEventKind.INCIDENT,
        ).inOrder()
        assertThat(content.counts.all).isEqualTo(3)
        assertThat(content.counts.alerts).isEqualTo(1)
        // The fixture incident is a Network incident, so the Network chip counts it and the network change.
        assertThat(content.counts.categories.getValue(IncidentCategory.NETWORK)).isEqualTo(2)
        assertThat(content.counts.categories.getValue(IncidentCategory.PHONE)).isEqualTo(1)
        // The lanes and the charts keep the plain changes.
        assertThat(content.days.single().changesMs).containsExactly(DAY_START + 4 * HOUR)
        assertThat(content.days.single().cellChangesMs.getValue(0)).hasSize(1)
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
        val events = (0 until 250).map { TimelineFixtures.arrival(DAY_START + it * MINUTE) }
        val content = ready(listOf(TimelineFixtures.day(events = events)))
        assertThat(content.rows).hasSize(TimelineContent.MAX_ROWS)
        assertThat(content.hiddenRows).isEqualTo(50)
        // Newest first: the newest event is kept.
        assertThat(content.rows.first().endMs).isEqualTo(DAY_START + 249 * MINUTE)
    }

    // ---- monitoring gaps ----

    @Test
    fun `a monitoring gap is never a row and a day with no data lists no rows`() {
        val gapOnly = listOf(TimelineFixtures.day(blind = listOf(TimeSpan(DAY_START, DAY_START + HOUR))))
        assertThat(ready(gapOnly).rows).isEmpty()
        val noData = TimelineFixtures.day(tracks = emptyList(), blind = listOf(TimeSpan(DAY_START, NOW)))
        val content = ready(listOf(noData))
        assertThat(content.rows).isEmpty()
        assertThat(content.sims).isEmpty()
    }

    // ---- filters and scope ----

    @Test
    fun `each filter keeps its own kind of event and a visit to a cell that is not new is never a row`() {
        val events = listOf(
            TimelineFixtures.incident(DAY_START + HOUR, 1, Verdict.LIKELY_ATTACK),
            TimelineFixtures.networkChange(DAY_START + 2 * HOUR, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE),
            TimelineFixtures.cellChange(DAY_START + 3 * HOUR),
            TimelineFixtures.nightJarChange(DAY_START + 4 * HOUR),
            TimelineFixtures.arrival(DAY_START + 5 * HOUR),
        )
        fun kinds(filter: TimelineFilter) =
            events.filter { matches(it, filter, TimelineScope.NONE) }.map { it.kind }
        assertThat(kinds(TimelineFilter.ALL)).containsExactly(
            TimelineEventKind.INCIDENT,
            TimelineEventKind.NETWORK_CHANGE,
            TimelineEventKind.NIGHTJAR_CHANGE,
            TimelineEventKind.ARRIVAL,
        ).inOrder()
        assertThat(kinds(TimelineFilter.INCIDENTS)).containsExactly(TimelineEventKind.INCIDENT)
    }

    @Test
    fun `a cell scope lists the visits to that cell, a SIM scope lists the new cell and the changes of the phone`() {
        val cell = TimelineFixtures.cellChange(DAY_START + HOUR, TimelineFixtures.newCell)
        val other = TimelineFixtures.cellChange(DAY_START + 2 * HOUR, TimelineFixtures.homeCell)
        val change = TimelineFixtures.nightJarChange(DAY_START + 3 * HOUR)
        val events = listOf(cell, other, change)
        val cellScope = TimelineScope(cellKey = "gsm:001-01:1:2")
        assertThat(events.filter { matches(it, TimelineFilter.ALL, cellScope) }).containsExactly(cell)
        assertThat(events.filter { matches(it, TimelineFilter.ALL, TimelineScope(simSlot = 0)) })
            .containsExactly(cell, change)
        // The Alerts filter never lists a visit, also in a cell scope.
        assertThat(events.filter { matches(it, TimelineFilter.INCIDENTS, cellScope) }).isEmpty()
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
        assertThat(checkOf(IncidentType.NETWORK_DOWNGRADED)).isEqualTo(CheckKind.NETWORK_TYPE)
        assertThat(checkOf(IncidentType.DEVICE_INTEGRITY)).isNull()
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
            TimelineFixtures.incident(DAY_START + 700 * MINUTE, 2, Verdict.INFO, IncidentType.NETWORK_DOWNGRADED),
            TimelineFixtures.cellChange(DAY_START + 601 * MINUTE, TimelineFixtures.newCell),
            TimelineFixtures.cellChange(DAY_START + 602 * MINUTE, TimelineFixtures.homeCell),
        )
        val tiles = ready(listOf(TimelineFixtures.day(tracks = tracks, events = events))).tiles.associateBy { it.kind }
        assertThat(tiles.getValue(TileKind.INCIDENTS).value).isEqualTo(1L)
        assertThat(tiles.getValue(TileKind.TWO_G).value).isEqualTo(2 * MINUTE)
        assertThat(tiles.getValue(TileKind.TWO_G).simIndex).isNull()
        assertThat(tiles.getValue(TileKind.NEW_CELLS).value).isEqualTo(1L)
    }

    @Test
    fun `with two SIMs the 2G tile shows the SIM with the most 2G time and names it`() {
        val twoG = TimelineFixtures.track(
            SIM1, "Jio", Triple(DAY_START, DAY_START + 5 * MINUTE, NetType.NET_TYPE_GSM),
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

    // ---- Info rows and category chips ----

    private val alertEncryption =
        TimelineFixtures.incident(DAY_START + HOUR, 1, Verdict.LIKELY_ATTACK, IncidentType.ENCRYPTION_OFF)
    private val alertIdentity =
        TimelineFixtures.incident(DAY_START + 2 * HOUR, 2, Verdict.WORTH_A_LOOK, IncidentType.SIM_ID_REQUESTED)
    private val infoIdentity =
        TimelineFixtures.incident(DAY_START + 3 * HOUR, 3, Verdict.INFO, IncidentType.SIM_ID_REQUESTED)

    @Test
    fun `an Info incident is never an event row, and the store folds are the Info rows`() {
        assertThat(matches(infoIdentity, TimelineFilter.ALL, TimelineScope.NONE)).isFalse()
        val days = listOf(TimelineFixtures.day(events = listOf(alertEncryption, infoIdentity)))
        val folds = listOf(fold(IncidentType.SIM_ID_REQUESTED, count = 14, ids = listOf(3)))
        val content = ready(days, folds = folds)
        assertThat(content.rows.map { it.incidentId }).containsExactly(1L)
        val row = content.infoRows.single()
        assertThat(row.type).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(row.count).isEqualTo(14)
        assertThat(row.simIndexes).containsExactly(0)
        assertThat(row.incidentId).isEqualTo(3L)
    }

    @Test
    fun `an Info row opens an incident only when one stored incident holds it`() {
        val folds = listOf(
            fold(IncidentType.SIM_ID_REQUESTED, ids = listOf(3)),
            fold(IncidentType.LOCATION_REQUESTED, ids = listOf(4, 5)),
            // Only the daily count is left after the full detail aged out.
            fold(IncidentType.SIM_COMMAND, count = 9),
        )
        val byType = ready(listOf(TimelineFixtures.day()), folds = folds).infoRows.associate { it.type to it.incidentId }
        assertThat(byType).containsExactly(
            IncidentType.SIM_ID_REQUESTED, 3L,
            IncidentType.LOCATION_REQUESTED, null,
            IncidentType.SIM_COMMAND, null,
        )
    }

    @Test
    fun `without the store the Info incidents of the day reads fold by day, type and SIM`() {
        val a = TimelineFixtures.incident(DAY_START + 3 * HOUR, 3, Verdict.INFO, IncidentType.SIM_ID_REQUESTED)
        val b = TimelineFixtures.incident(DAY_START + 5 * HOUR, 4, Verdict.INFO, IncidentType.SIM_ID_REQUESTED)
        val again = TimelineFixtures.incident(DAY_START + 3 * HOUR + MINUTE, 3, Verdict.INFO, IncidentType.SIM_ID_REQUESTED)
        val other = TimelineFixtures.incident(
            DAY_START + 6 * HOUR, 5, Verdict.INFO, IncidentType.SIM_ID_REQUESTED, sim = SIM1,
        )
        val content = ready(listOf(TimelineFixtures.day(events = listOf(a, b, again, other))), folds = null)
        assertThat(content.rows).isEmpty()
        // Newest first. Two events of incident 3 count once.
        assertThat(content.infoRows.map { it.simIndexes to it.count })
            .containsExactly(listOf(1) to 1, listOf(0) to 2).inOrder()
        assertThat(content.counts.of(IncidentCategory.IDENTITY)).isEqualTo(2)
    }

    @Test
    fun `a store without Info rows shows none, also when the day reads hold an Info incident`() {
        val days = listOf(TimelineFixtures.day(events = listOf(infoIdentity)))
        val content = ready(days, folds = emptyList())
        assertThat(content.infoRows).isEmpty()
        assertThat(content.rows).isEmpty()
    }

    @Test
    fun `one closed Info incident is no alert in the tile or the chip, and is one findable Info row under All`() {
        val closedInfo = TimelineFixtures.incident(
            TimelineFixtures.startOf(TODAY.minusDays(5)) + HOUR, 7, Verdict.INFO, IncidentType.UNTRUSTED_TOWER,
        )
        val days = listOf(TimelineFixtures.day(day = TODAY.minusDays(5), events = listOf(closedInfo)))
        val folds = listOf(
            fold(IncidentType.UNTRUSTED_TOWER, day = TODAY.minusDays(5), ids = listOf(7)),
        )
        // The range summary of the store counts alerts only, so one Info incident gives 0.
        val summary = RangeSummary(
            from = TODAY.minusDays(6),
            days = (0L..6L).map { RangeDay(TODAY.minusDays(6 - it), monitored = true) },
            totals = RangeTotals(incidents = 0),
        )
        for (withSummary in listOf(summary, null)) {
            val content = ready(days, range = TimelineRange.WEEK, summary = withSummary, folds = folds)
            assertThat(content.tiles.first { it.kind == TileKind.INCIDENTS }.value).isEqualTo(0L)
            assertThat(content.counts.alerts).isEqualTo(0)
            assertThat(content.counts.all).isEqualTo(1)
            assertThat(content.rows).isEmpty()
            assertThat(content.infoRows.map { it.incidentId }).containsExactly(7L)
            val alerts = ready(days, range = TimelineRange.WEEK, summary = withSummary, filter = TimelineFilter.INCIDENTS, folds = folds)
            assertThat(alerts.rows).isEmpty()
            assertThat(alerts.infoRows).isEmpty()
        }
    }

    @Test
    fun `a category shows its alert rows and Info rows, and the counts ignore the chip`() {
        val days = listOf(
            TimelineFixtures.day(events = listOf(alertEncryption, alertIdentity, TimelineFixtures.cellChange(DAY_START + 4 * HOUR))),
        )
        val folds = listOf(
            fold(IncidentType.SIM_ID_REQUESTED, count = 3),
            fold(IncidentType.LOCATION_REQUESTED, count = 2),
        )
        val identity = ready(days, category = IncidentCategory.IDENTITY, folds = folds)
        assertThat(identity.rows.map { it.incidentId }).containsExactly(2L)
        assertThat(identity.infoRows.map { it.type }).containsExactly(IncidentType.SIM_ID_REQUESTED)

        val all = ready(days, folds = folds)
        assertThat(identity.counts).isEqualTo(all.counts)
        // Two alerts and two Info rows; the cell change is no row. An Info row counts once however many findings it holds.
        assertThat(all.counts.all).isEqualTo(4)
        assertThat(all.counts.alerts).isEqualTo(2)
        assertThat(all.counts.of(IncidentCategory.IDENTITY)).isEqualTo(2)
        assertThat(all.counts.of(IncidentCategory.ENCRYPTION)).isEqualTo(1)
        assertThat(all.counts.of(IncidentCategory.LOCATION)).isEqualTo(1)
        assertThat(all.counts.of(IncidentCategory.TOWERS)).isEqualTo(0)
        assertThat(all.counts.categories.keys).containsExactlyElementsIn(IncidentCategory.entries)
    }

    @Test
    fun `a category without rows is empty and keeps its zero count`() {
        val days = listOf(TimelineFixtures.day(events = listOf(alertEncryption)))
        val content = ready(days, category = IncidentCategory.PHONE, folds = emptyList())
        assertThat(content.rows).isEmpty()
        assertThat(content.infoRows).isEmpty()
        assertThat(content.items()).isEmpty()
        assertThat(content.counts.of(IncidentCategory.PHONE)).isEqualTo(0)
        assertThat(content.counts.of(IncidentCategory.ENCRYPTION)).isEqualTo(1)
    }

    @Test
    fun `the Alerts filter lists alert rows only and never an Info row`() {
        val days = listOf(
            TimelineFixtures.day(events = listOf(alertEncryption, TimelineFixtures.cellChange(DAY_START + 4 * HOUR))),
        )
        val content = ready(days, filter = TimelineFilter.INCIDENTS, folds = listOf(fold()))
        assertThat(content.rows.map { it.kind }).containsExactly(TimelineEventKind.INCIDENT)
        assertThat(content.infoRows).isEmpty()
        assertThat(content.counts.all).isEqualTo(2)
        assertThat(content.counts.alerts).isEqualTo(1)
    }

    @Test
    fun `the Info fold of the day reads keeps every SIM of the incident`() {
        // One incident whose findings come from both SIMs: the row is one row for both SIMs.
        val onSim0 = TimelineFixtures.incident(DAY_START + 3 * HOUR, 3, Verdict.INFO, IncidentType.SIM_ID_REQUESTED, sim = SIM0)
        val onSim1 = TimelineFixtures.incident(DAY_START + 4 * HOUR, 3, Verdict.INFO, IncidentType.SIM_ID_REQUESTED, sim = SIM1)
        val content = ready(listOf(TimelineFixtures.day(events = listOf(onSim0, onSim1))), folds = null)
        val row = content.infoRows.single()
        assertThat(row.simIndexes).containsExactly(0, 1).inOrder()
        assertThat(row.count).isEqualTo(1)
    }

    @Test
    fun `a scope narrows the Info rows like the event rows`() {
        val folds = listOf(
            fold(IncidentType.SIM_ID_REQUESTED, sims = setOf(SIM0), ids = listOf(3)),
            fold(IncidentType.LOCATION_REQUESTED, sims = setOf(SIM1)),
            fold(IncidentType.SIM_COMMAND, sims = setOf(SimSlot.DEVICE)),
        )
        fun types(scope: TimelineScope) =
            ready(listOf(TimelineFixtures.day()), scope = scope, folds = folds).infoRows.map { it.type }
        assertThat(types(TimelineScope.NONE)).hasSize(3)
        // A row of the whole phone stays in a SIM scope, like a device-wide event.
        assertThat(types(TimelineScope(simSlot = 1)))
            .containsExactly(IncidentType.LOCATION_REQUESTED, IncidentType.SIM_COMMAND)
        assertThat(types(TimelineScope(incidentId = 3))).containsExactly(IncidentType.SIM_ID_REQUESTED)
        assertThat(types(TimelineScope(cellKey = "gsm:001-01:1:2"))).isEmpty()
        assertThat(types(TimelineScope(checkId = CheckKind.IDENTITY_REQUESTS.key)))
            .containsExactly(IncidentType.SIM_ID_REQUESTED)
        assertThat(types(TimelineScope(checkId = "unknown-check"))).isEmpty()
    }

    @Test
    fun `an Info row of a day outside the window never shows`() {
        val folds = listOf(fold(day = TODAY.minusDays(3)), fold(day = TODAY))
        val content = ready(listOf(TimelineFixtures.day()), folds = folds)
        assertThat(content.infoRows.map { it.day }).containsExactly(TODAY)
        val week = ready(listOf(TimelineFixtures.day()), range = TimelineRange.WEEK, folds = folds)
        assertThat(week.infoRows.map { it.day }).containsExactly(TODAY, TODAY.minusDays(3)).inOrder()
    }

    @Test
    fun `the cap holds event rows and Info rows together and counts what it leaves out`() {
        val folds = (0 until TimelineContent.MAX_ROWS + 5).map { fold(firstMs = DAY_START + it * MINUTE) }
        val content = ready(listOf(TimelineFixtures.day(events = listOf(alertEncryption))), folds = folds)
        assertThat(content.rows).hasSize(1)
        assertThat(content.infoRows).hasSize(TimelineContent.MAX_ROWS - 1)
        assertThat(content.hiddenRows).isEqualTo(6)
        // The chips count the whole range, also what the cap leaves out.
        assertThat(content.counts.all).isEqualTo(TimelineContent.MAX_ROWS + 6)
        assertThat(content.items()).hasSize(TimelineContent.MAX_ROWS)
    }

    @Test
    fun `an Info row sits after the alerts of its day and a newer day comes first`() {
        val folds = listOf(
            fold(day = TODAY, firstMs = DAY_START + 20 * HOUR),
            fold(day = TODAY.minusDays(1), firstMs = TimelineFixtures.startOf(TODAY.minusDays(1)) + 22 * HOUR),
        )
        val days = listOf(
            TimelineFixtures.day(day = TODAY.minusDays(1)),
            TimelineFixtures.day(events = listOf(alertEncryption)),
        )
        val content = ready(days, range = TimelineRange.WEEK, folds = folds)
        val items = content.items()
        assertThat(items.map { it::class.simpleName }).containsExactly("Event", "Info", "Info").inOrder()
        assertThat(items.map { it.day }).containsExactly(TODAY, TODAY, TODAY.minusDays(1)).inOrder()
    }
}
