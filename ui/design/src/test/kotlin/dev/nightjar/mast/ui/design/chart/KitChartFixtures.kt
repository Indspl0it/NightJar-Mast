package dev.nightjar.mast.ui.design.chart

import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.radio.SignalBarSample
import dev.nightjar.mast.ui.design.chart.radio.SignalBarsData
import dev.nightjar.mast.ui.design.chart.radio.SignalHistoryData
import dev.nightjar.mast.ui.design.chart.time.AttackExampleData
import dev.nightjar.mast.ui.design.chart.time.CalendarDay
import dev.nightjar.mast.ui.design.chart.time.CoverageBarDay
import dev.nightjar.mast.ui.design.chart.time.CoverageBarsData
import dev.nightjar.mast.ui.design.chart.time.DayLadderData
import dev.nightjar.mast.ui.design.chart.time.DayRow
import dev.nightjar.mast.ui.design.chart.time.DayRowMark
import dev.nightjar.mast.ui.design.chart.time.DayRowsData
import dev.nightjar.mast.ui.design.chart.time.CountBarsData
import dev.nightjar.mast.ui.design.chart.time.RateBinsData
import dev.nightjar.mast.ui.design.chart.time.ReplayMark
import dev.nightjar.mast.ui.design.chart.time.ReplayWeekData
import dev.nightjar.mast.ui.design.chart.time.RestartMark
import dev.nightjar.mast.ui.design.chart.time.RestartWeekData
import dev.nightjar.mast.ui.design.chart.time.LadderMark
import dev.nightjar.mast.ui.design.chart.time.LadderSim
import dev.nightjar.mast.ui.design.chart.time.LevelRun
import dev.nightjar.mast.ui.design.chart.time.LevelWindow
import dev.nightjar.mast.ui.design.chart.time.MonthCalendarData
import dev.nightjar.mast.ui.design.chart.time.NetworkShare
import dev.nightjar.mast.ui.design.chart.time.ProtectionLevel
import dev.nightjar.mast.ui.design.chart.time.ScheduleDay
import dev.nightjar.mast.ui.design.chart.time.ScheduleWeekData
import dev.nightjar.mast.ui.design.chart.time.StripTime
import dev.nightjar.mast.ui.design.chart.time.UseDay
import dev.nightjar.mast.ui.design.chart.time.UseStripData
import dev.nightjar.mast.ui.design.chart.tower.MiniMapCentre
import dev.nightjar.mast.ui.design.chart.tower.MiniMapData
import java.time.LocalDate
import java.time.YearMonth
import dev.nightjar.mast.ui.design.chart.incident.SequenceDirection
import dev.nightjar.mast.ui.design.chart.incident.SequenceChartData
import dev.nightjar.mast.ui.design.chart.incident.SequenceEntry
import dev.nightjar.mast.ui.design.chart.incident.SequenceParty
import dev.nightjar.mast.ui.design.chart.incident.WindowChange
import dev.nightjar.mast.ui.design.chart.incident.WindowLadderData
import dev.nightjar.mast.ui.design.chart.incident.WindowMark
import dev.nightjar.mast.ui.design.chart.radio.Carrier
import dev.nightjar.mast.ui.design.chart.radio.NeighbourRow
import dev.nightjar.mast.ui.design.chart.radio.NeighbourRowsData
import java.time.ZoneId

/** Fixed data for the kit chart tests. Fixed day, zone and clock, so every state is the same on each run. */
internal object KitChartFixtures {
    val zone: ZoneId = ZoneId.of("UTC")
    val today: LocalDate = LocalDate.of(2026, 11, 30)
    private val hour = 3_600_000L
    private val dayStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val nowMillis = dayStart + 14 * hour + 6 * 60_000L

    private fun span(date: LocalDate, from: Double, to: Double, type: ChartNetworkType): ChartSpan<ChartNetworkType> {
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        return ChartSpan(start + (from * hour).toLong(), start + (to * hour).toLong(), SpanState.Known(type))
    }

    val signalBars = SignalBarsData(
        samples = List(60) { i ->
            when {
                i in 20..23 -> SignalBarSample(null, null)
                i < 30 -> SignalBarSample(-92 + (i % 5) - 2, ChartNetworkType.FiveG)
                i in 44..46 -> SignalBarSample(-118, ChartNetworkType.TwoG)
                else -> SignalBarSample(-96 + (i % 7) - 3, ChartNetworkType.FourG)
            }
        },
        changeIndexes = listOf(45),
    )

    /** SIM detail signal: 61 minutes on 5G, a cell change at minute 19, two minutes without a reading. */
    val signalHistory = SignalHistoryData(
        series = listOf(
            dev.nightjar.mast.ui.design.chart.radio.SignalMetricSeries(
                dev.nightjar.mast.ui.design.chart.radio.SignalMetric.Rsrp,
                List(61) { i -> if (i in 30..31) null else -91 + (i % 9) - 4 },
                quality = "Good",
            ),
            dev.nightjar.mast.ui.design.chart.radio.SignalMetricSeries(
                dev.nightjar.mast.ui.design.chart.radio.SignalMetric.Rsrq,
                List(61) { i -> if (i in 30..31) null else -10 + (i % 5) - 2 },
                quality = "Good",
            ),
            dev.nightjar.mast.ui.design.chart.radio.SignalMetricSeries(
                dev.nightjar.mast.ui.design.chart.radio.SignalMetric.Sinr,
                List(61) { i -> if (i in 30..31) null else 15 + (i % 7) - 3 },
                quality = "Good",
            ),
        ),
        networks = List(61) { ChartNetworkType.FiveG },
        cellChangeIndexes = listOf(19),
        startMillis = nowMillis - 60 * 60_000L,
        endMillis = nowMillis,
        zone = zone,
    )

    private fun weekRow(offset: Int): DayRow {
        val date = today.minusDays(offset.toLong())
        val sim1 = listOf(span(date, 0.0, 9.0, ChartNetworkType.FourG), span(date, 9.0, 24.0, ChartNetworkType.FiveG))
        val sim2 = listOf(span(date, 0.0, 24.0, ChartNetworkType.FourG))
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        return DayRow(
            date = date,
            label = date.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() } + " " + date.dayOfMonth,
            lanes = if (offset == 2) listOf(sim1.take(1), sim2) else listOf(sim1, sim2),
            marks = when (offset) {
                0 -> listOf(DayRowMark(start + 14 * hour, ChartMarkLevel.Bad))
                1 -> listOf(DayRowMark(start + 16 * hour + 30 * 60_000L, ChartMarkLevel.Warn))
                else -> emptyList()
            },
            changes = if (offset == 0) listOf(start + 14 * hour + 3 * 60_000L) else emptyList(),
            selected = offset == 0,
            observedUntilMillis = if (offset == 0) nowMillis else null,
        )
    }

    val dayRows = DayRowsData(zone, (6 downTo 0).map { weekRow(it) }.reversed())

    val dayLadder = DayLadderData(
        date = today,
        zone = zone,
        nowMillis = nowMillis,
        sims = listOf(
            LadderSim(
                title = "SIM 1 · Carrier A",
                spans = listOf(
                    span(today, 0.0, 6.5, ChartNetworkType.FourG),
                    span(today, 6.5, 14.0, ChartNetworkType.FiveG),
                    span(today, 14.0, 14.05, ChartNetworkType.TwoG),
                    span(today, 14.05, 14.1, ChartNetworkType.FiveG),
                ),
                marks = listOf(LadderMark(dayStart + 14 * hour + 60_000L, ChartMarkLevel.Bad, "Encryption off")),
                cellChanges = listOf(dayStart + 3 * hour),
                nightJarChanges = listOf(dayStart + 14 * hour + 3 * 60_000L),
                notEncrypted = listOf((dayStart + 14 * hour)..(dayStart + 14 * hour + 4 * 60_000L)),
            ),
            LadderSim(
                title = "SIM 2 · Carrier B",
                spans = listOf(span(today, 0.0, 14.1, ChartNetworkType.FourG)),
                cellChanges = listOf(dayStart + 9 * hour + 10 * 60_000L, dayStart + 9 * hour + 20 * 60_000L),
            ),
        ),
    )

    val networkShare = NetworkShare(
        mapOf(
            ChartNetworkType.FiveG to 52 * hour,
            ChartNetworkType.FourG to 47 * hour,
            ChartNetworkType.ThreeG to 300_000L,
            ChartNetworkType.TwoG to 120_000L,
        ),
        unknownMillis = 6 * hour,
    )

    val month: MonthCalendarData = run {
        val ym = YearMonth.of(2026, 11)
        val days = (1..30).map { d ->
            val date = ym.atDay(d)
            val sim1 = buildList {
                add(span(date, 0.0, 6.0 + d % 4, ChartNetworkType.FourG))
                add(span(date, 6.0 + d % 4, 22.0, ChartNetworkType.FiveG))
                if (d != 28) add(span(date, 22.0, 24.0, ChartNetworkType.FourG))
            }
            CalendarDay(
                date = date,
                sims = listOf(sim1, listOf(span(date, 0.0, 24.0, ChartNetworkType.FourG))),
                incident = when (d) {
                    9, 29 -> ChartMarkLevel.Warn
                    26, 30 -> ChartMarkLevel.Bad
                    else -> null
                },
            )
        }
        MonthCalendarData(ym, zone, days, today = today)
    }

    private val incidentStart = nowMillis - 12 * 60_000L

    val windowLadder = WindowLadderData(
        startMillis = incidentStart,
        endMillis = nowMillis + 12 * 60_000L,
        zone = zone,
        spans = listOf(
            ChartSpan(incidentStart, incidentStart + 10 * 60_000L, SpanState.Known(ChartNetworkType.FiveG)),
            ChartSpan(incidentStart + 10 * 60_000L, incidentStart + 14 * 60_000L, SpanState.Known(ChartNetworkType.TwoG)),
            ChartSpan(incidentStart + 14 * 60_000L, nowMillis + 12 * 60_000L, SpanState.Known(ChartNetworkType.FourG)),
        ),
        notEncrypted = listOf((incidentStart + 10 * 60_000L)..(incidentStart + 14 * 60_000L)),
        change = WindowChange(incidentStart + 12 * 60_000L, "2G blocked"),
        mark = WindowMark(incidentStart + 10 * 60_000L, ChartMarkLevel.Bad),
    )

    val messageSequence = SequenceChartData(
        SequenceParty("Phone", "SIM 1"),
        SequenceParty("Cell 50117", "2G · new"),
        listOf(
            SequenceEntry("14:01:01", SequenceDirection.PhoneToCell, "Attach request"),
            SequenceEntry("14:01:05", SequenceDirection.CellToPhone, "Identity request"),
            SequenceEntry("14:01:09", SequenceDirection.CellToPhone, "Ciphering mode command", flagged = true),
            SequenceEntry("14:01:10", SequenceDirection.PhoneToCell, "Ciphering mode complete"),
        ),
    )

    val neighbourRows = NeighbourRowsData(
        listOf(
            NeighbourRow("PCI 211", -84, ChartNetworkType.FiveG, serving = true),
            NeighbourRow("PCI 87", -97, ChartNetworkType.FourG),
            NeighbourRow("PCI 340", -112, ChartNetworkType.FourG),
            NeighbourRow("PCI 12", null, null),
        ),
        "Serving cell first. Bars use -140 to -44 dBm.",
    )

    val carriers = listOf(
        Carrier("n78", 100, true, ChartNetworkType.FiveG),
        Carrier("n41", 20, false, ChartNetworkType.FiveG),
    )

    val rateBins = RateBinsData(
        dayLabels = listOf("Tue", "Wed", "Thu", "Fri", "Sat", "Sun", "Mon"),
        counts = List(56) { if (it == 45) 4 else if (it % 7 == 1) 1 else 0 },
        usualLow = 0,
        usualHigh = 1,
        incidents = List(56) { if (it == 45) ChartMarkLevel.Warn else null },
    )

    val countBars = CountBarsData(
        counts = listOf(0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 4, 0, 0, 0),
        marked = setOf(26),
        axisLabels = listOf("31 Oct", "15 Nov", "30 Nov"),
    )

    val restartWeek = RestartWeekData(
        listOf("Tue", "Wed", "Thu", "Fri", "Sat", "Sun", "Mon"),
        listOf(RestartMark(2, 0.4f, true), RestartMark(2, 0.7f, true), RestartMark(6, 0.45f, false)),
    )

    val replayWeek = ReplayWeekData(
        listOf("Tue", "Wed", "Thu", "Fri", "Sat", "Sun", "Mon"),
        listOf(ReplayMark(2.4f, ChartMarkLevel.Warn), ReplayMark(5.6f, ChartMarkLevel.Bad)),
    )

    val useStrip = UseStripData(
        today,
        (0 until 14).filter { it != 4 }.map { i ->
            UseDay(today.minusDays(i.toLong()), (2 + (i * 5) % 9) * hour, ChartNetworkType.FiveG)
        },
    )

    val coverage = CoverageBarsData(
        today,
        listOf(
            CoverageBarDay(today.minusDays(6), 0.96f),
            CoverageBarDay(today.minusDays(5), 1f),
            CoverageBarDay(today.minusDays(4), 1f),
            CoverageBarDay(today.minusDays(3), 1f),
            CoverageBarDay(today.minusDays(2), 0.79f),
            CoverageBarDay(today.minusDays(1), 1f),
            CoverageBarDay(today, 0.87f),
        ),
    )

    val miniMap = MiniMapData(
        viewWidthMetres = 2_000.0,
        estimateRadiusMetres = 400.0,
        centre = MiniMapCentre.Known,
        otherCells = listOf(500.0 to 200.0, -600.0 to -300.0, 150.0 to -450.0),
    )

    val scheduleWeek = ScheduleWeekData(
        days = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun").mapIndexed { i, label ->
            ScheduleDay(
                label = label,
                windows = buildList {
                    add(LevelWindow(23 * 60, 6 * 60, ProtectionLevel.Lockdown))
                    if (i < 5) add(LevelWindow(9 * 60, 18 * 60, ProtectionLevel.Watch))
                },
                today = i == 0,
            )
        },
        defaultLevel = ProtectionLevel.Guard,
        nowMinute = 14 * 60 + 6,
    )

    val attackExample = AttackExampleData(
        lengthMinutes = 120,
        runs = listOf(
            LevelRun(0, 60, ProtectionLevel.Guard),
            LevelRun(60, 120, ProtectionLevel.Lockdown),
        ),
        attackMinute = 60,
        times = listOf(StripTime(60, "14:01"), StripTime(120, "15:01")),
    )
}
