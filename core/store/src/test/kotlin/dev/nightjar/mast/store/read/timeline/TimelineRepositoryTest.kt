package dev.nightjar.mast.store.read.timeline

import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.fake.FakeStore
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class TimelineRepositoryTest {

    private val utc: ZoneId = ZoneOffset.UTC
    private val today: LocalDate = LocalDate.of(2026, 11, 20)
    private val start: Long = today.atStartOfDay(utc).toInstant().toEpochMilli()
    private val now: Long = start + 12 * HOUR
    private val store = FakeStore()
    private val repository =
        TimelineRepository(store.timelineDao, store.sampleDao, store.incidentDao, { now }, { utc })

    private suspend fun sim(n: Int): Long =
        store.eventDao.upsertSim(SimRow(iccidHash = "hash-$n", chipColor = "sim_a", firstSeenMs = 0, lastSeenMs = 0))

    private suspend fun incident(openedMs: Long, verdict: Int, sims: List<Long>): Long {
        val id = store.incidentDao.insertIncident(
            IncidentRow(
                kind = "forced_2g",
                verdict = verdict,
                verdictMax = verdict,
                verdictPreGate = verdict,
                state = "closed",
                signatureHash = "sig-$openedMs",
                openedMs = openedMs,
                lastMs = openedMs + MINUTE,
                closedMs = openedMs + MINUTE,
                ruleVersion = "1",
            ),
        )
        if (sims.isNotEmpty()) store.incidentDao.addSims(id, sims)
        return id
    }

    private fun rollup(simId: Long, minuteMs: Long, cellKey: String?, seconds: String = """{"lte":60}""") =
        CellSampleRollupRow(simId, minuteMs, cellKey = cellKey, netTypeSeconds = seconds, sampleCount = 12)

    private suspend fun span(
        simId: Long,
        startMs: Long,
        endMs: Long?,
        netType: String,
        cellKey: String? = null,
        cipher: String? = null,
    ) {
        val row = NetTypeSpanRow(
            simId = simId,
            startMs = startMs,
            endMs = endMs,
            netType = netType,
            cipher = cipher,
            cellKey = cellKey,
        )
        store.sampleDao.insertSpan(row)
    }

    private suspend fun gap(startMs: Long, endMs: Long?, simId: Long? = null) {
        val row = MonitoringGapRow(startMs = startMs, endMs = endMs, cause = "reboot", simId = simId)
        store.modemHealthDao.insertGap(row)
    }

    // ---- Fourteen-day strip --------------------------------------------------------------------

    @Test
    fun fourteenDayStripSumsEachDayOfOneSim() = runTest {
        val sim1 = sim(1)
        val sim2 = sim(2)
        incident(start + HOUR, verdict = 1, sims = listOf(sim1))
        incident(start + 2 * HOUR, verdict = 2, sims = listOf(sim2))
        incident(start - 5 * HOUR, verdict = 0, sims = emptyList())
        store.sampleDao.upsertRollups(
            listOf(
                rollup(sim1, start, "c1", """{"lte":42,"nr":18}"""),
                rollup(sim1, start + MINUTE, "c1", """{"lte":42,"nr":18}"""),
                rollup(sim1, start + 2 * MINUTE, "c1", "not json"),
                rollup(sim2, start, "c9", """{"gsm":60}"""),
            ),
        )
        gap(start + HOUR, start + 2 * HOUR)
        gap(start + 4 * HOUR, start + 5 * HOUR, simId = sim2)
        gap(now - 30 * MINUTE, null)

        val strip = repository.fourteenDayStrip(sim1)

        assertEquals(14, strip.days.size)
        assertEquals(today.minusDays(13), strip.days.first().day)
        assertEquals(today, strip.days.last().day)
        val last = strip.days.last()
        assertEquals(1, last.worstVerdict)
        assertEquals(1, last.incidentCount)
        assertEquals(linkedMapOf("lte" to 84L, "nr" to 36L), last.netTypeSeconds)
        assertEquals(listOf("lte", "nr"), last.netTypeSeconds.keys.toList())
        assertEquals(3_600L + 1_800L, last.gapSeconds)
        val yesterday = strip.days[12]
        assertEquals(0, yesterday.worstVerdict)
        assertEquals(1, yesterday.incidentCount)
        assertEquals(emptyMap(), yesterday.netTypeSeconds)
        assertNull(strip.days.first().worstVerdict)
        assertEquals(0, strip.days.first().incidentCount)
        // Three rollup minutes of data today, none in a gap. No data on the other days.
        assertEquals(180L, last.coveredSeconds)
        assertTrue(!last.noData)
        assertTrue(yesterday.noData)
        assertTrue(strip.days.dropLast(1).all { it.noData })
        assertTrue(!strip.truncated)
    }

    @Test
    fun dayWithoutDataIsNotCleanAndSpansCountAsData() = runTest {
        val sim1 = sim(1)
        // Yesterday: a span from 06:00 to 10:00, of which 08:00 to 09:00 is a gap.
        val yesterdayStart = start - DAY
        span(sim1, yesterdayStart + 6 * HOUR, yesterdayStart + 10 * HOUR, "lte")
        gap(yesterdayStart + 8 * HOUR, yesterdayStart + 9 * HOUR, simId = sim1)
        // Two days ago: data only inside a gap.
        val twoDaysAgo = start - 2 * DAY
        store.sampleDao.upsertRollups(listOf(rollup(sim1, twoDaysAgo + HOUR, "c1")))
        gap(twoDaysAgo, twoDaysAgo + 2 * HOUR)
        // Today: an open span from 11:00, counted up to now (12:00).
        span(sim1, start + 11 * HOUR, null, "nr")

        val strip = repository.fourteenDayStrip(sim1)

        val todayEntry = strip.days[13]
        val yesterday = strip.days[12]
        val before = strip.days[11]
        assertEquals(3_600L, todayEntry.coveredSeconds)
        assertEquals(3L * 3_600L, yesterday.coveredSeconds)
        assertEquals(0L, before.coveredSeconds)
        assertTrue(before.noData)
        assertEquals(null, before.worstVerdict)
        assertTrue(strip.days.first().noData)
    }

    @Test
    fun stripThatReachesTheIncidentLimitIsTruncated() = runTest {
        val sim1 = sim(1)
        repeat(TimelineRepository.MAX_INCIDENTS + 1) { i ->
            incident(start + i * 1_000L, verdict = 1, sims = listOf(sim1))
        }
        val strip = repository.fourteenDayStrip(sim1)
        assertTrue(strip.truncated)
        assertEquals(TimelineRepository.MAX_INCIDENTS, strip.days.last().incidentCount)
        assertTrue(repository.statusStrip24h(sim1).truncated)
    }

    // ---- Day lanes -----------------------------------------------------------------------------

    @Test
    fun dayLanesBuildCellsSpansIncidentsAndQuietPeriods() = runTest {
        val sim1 = sim(1)
        val sim2 = sim(2)
        span(sim1, start, start + 3 * HOUR, "lte", cellKey = "C")
        span(sim1, start + 3 * HOUR, null, "gsm", cellKey = "D")
        store.sampleDao.upsertRollups(
            listOf(
                rollup(sim1, start, "A"),
                rollup(sim1, start + MINUTE, "A"),
                rollup(sim1, start + 2 * MINUTE, "A"),
                rollup(sim1, start + 3 * MINUTE, "B"),
            ),
        )
        val incidentId = incident(start + 6 * HOUR, verdict = 2, sims = listOf(sim1))
        gap(start + 8 * HOUR, start + 9 * HOUR)
        store.modemHealthDao.insertRestart(ModemRestartRow(tsMs = start + 10 * HOUR))

        val lanes = repository.dayLanes(today, setOf(sim1, sim2))

        assertEquals(TimeRange(start, now), lanes.range)
        assertEquals(listOf(sim1, sim2), lanes.lanes.map { it.simId })
        val lane = lanes.lanes.first()
        assertEquals(
            listOf(
                CellSegment("A", TimeRange(start, start + 3 * MINUTE), CellSegmentSource.ROLLUP),
                CellSegment("B", TimeRange(start + 3 * MINUTE, start + 4 * MINUTE), CellSegmentSource.ROLLUP),
                CellSegment("C", TimeRange(start + 4 * MINUTE, start + 3 * HOUR), CellSegmentSource.SPAN),
                CellSegment("D", TimeRange(start + 3 * HOUR, now), CellSegmentSource.SPAN),
            ),
            lane.cells,
        )
        assertEquals(
            listOf(
                NetTypeSpan("lte", TimeRange(start, start + 3 * HOUR), null, open = false),
                NetTypeSpan("gsm", TimeRange(start + 3 * HOUR, now), null, open = true),
            ),
            lane.netTypes,
        )
        assertEquals(listOf(incidentId), lane.incidents.map { it.incidentId })
        assertEquals(
            listOf(
                TimeRange(start + 4 * MINUTE, start + 3 * HOUR),
                TimeRange(start + 3 * HOUR, start + 6 * HOUR),
                TimeRange(start + 6 * HOUR, start + 8 * HOUR),
                TimeRange(start + 10 * HOUR, now),
            ),
            lane.quietPeriods,
        )
        assertEquals(listOf(start + 10 * HOUR), lanes.restartsMs)
        assertEquals(listOf(TimeRange(start + 8 * HOUR, start + 9 * HOUR)), lanes.gaps)
        // A SIM with no data has no quiet period: no data is not quiet.
        val empty = lanes.lanes[1]
        assertTrue(empty.cells.isEmpty() && empty.netTypes.isEmpty() && empty.quietPeriods.isEmpty())
    }

    @Test
    fun deviceWideIncidentIsSeparateAndBreaksQuietPeriods() = runTest {
        val sim1 = sim(1)
        span(sim1, start, start + 10 * HOUR, "lte")
        incident(start + 5 * HOUR, verdict = 1, sims = emptyList())

        val lanes = repository.dayLanes(today, emptySet())

        assertEquals(1, lanes.deviceIncidents.size)
        val lane = lanes.lanes.single()
        assertTrue(lane.incidents.isEmpty())
        assertEquals(
            listOf(TimeRange(start, start + 5 * HOUR), TimeRange(start + 5 * HOUR, start + 10 * HOUR)),
            lane.quietPeriods,
        )
    }

    @Test
    fun futureDayHasEmptyLanes() = runTest {
        val sim1 = sim(1)
        val lanes = repository.dayLanes(today.plusDays(1), setOf(sim1))
        assertEquals(listOf(sim1), lanes.lanes.map { it.simId })
        assertTrue(lanes.lanes.single().netTypes.isEmpty())
        assertTrue(lanes.deviceIncidents.isEmpty() && lanes.gaps.isEmpty() && lanes.restartsMs.isEmpty())
    }

    @Test
    fun pastDayIsNotCutAtNow() = runTest {
        val sim1 = sim(1)
        val yesterday = today.minusDays(1)
        val yStart = start - DAY
        span(sim1, yStart + HOUR, null, "nr")
        val lanes = repository.dayLanes(yesterday, emptySet())
        assertEquals(TimeRange(yStart, start), lanes.range)
        assertEquals(TimeRange(yStart + HOUR, start), lanes.lanes.single().netTypes.single().range)
    }

    // ---- 24-hour strip -------------------------------------------------------------------------

    @Test
    fun statusStripCoversTheLast24Hours() = runTest {
        val sim1 = sim(1)
        val sim2 = sim(2)
        span(sim1, start - 30 * HOUR, start - 4 * HOUR, "lte")
        span(sim1, start - 4 * HOUR, null, "gsm", cipher = "off")
        span(sim2, start, null, "nr")
        val kept = incident(start + 6 * HOUR, verdict = 2, sims = listOf(sim1))
        incident(start + 7 * HOUR, verdict = 2, sims = listOf(sim2))
        incident(now - 30 * HOUR, verdict = 2, sims = listOf(sim1))
        store.modemHealthDao.insertRestart(ModemRestartRow(tsMs = start + 10 * HOUR))
        gap(start + HOUR, start + 2 * HOUR, simId = sim1)

        val strip = repository.statusStrip24h(sim1)

        assertEquals(TimeRange(now - DAY, now), strip.range)
        assertEquals(
            listOf(
                NetTypeSpan("lte", TimeRange(now - DAY, start - 4 * HOUR), null, open = false),
                NetTypeSpan("gsm", TimeRange(start - 4 * HOUR, now), "off", open = true),
            ),
            strip.netTypes,
        )
        assertEquals(listOf(EventMarkKind.INCIDENT, EventMarkKind.MODEM_RESTART), strip.marks.map { it.kind })
        assertEquals(kept, strip.marks.first().incident?.incidentId)
        assertEquals(listOf(TimeRange(start + HOUR, start + 2 * HOUR)), strip.gaps)
        assertEquals(0, strip.spansDropped)
        assertTrue(!strip.truncated)
    }

    @Test
    fun statusStripCountsDroppedSpans() = runTest {
        val sim1 = sim(1)
        val count = TimelineRepository.MAX_LANE_ITEMS + 3
        repeat(count) { i ->
            val begin = now - DAY + i * 1_000L
            span(sim1, begin, begin + 1_000L, if (i % 2 == 0) "lte" else "nr")
        }
        val strip = repository.statusStrip24h(sim1)
        assertEquals(TimelineRepository.MAX_LANE_ITEMS, strip.netTypes.size)
        assertEquals(3, strip.spansDropped)
        assertTrue(strip.truncated)
    }

    @Test
    fun emptyStoreGivesEmptyResults() = runTest {
        val strip = repository.statusStrip24h(7)
        assertTrue(strip.netTypes.isEmpty() && strip.marks.isEmpty() && strip.gaps.isEmpty())
        val days = repository.fourteenDayStrip(7)
        assertTrue(days.days.all { it.incidentCount == 0 && it.gapSeconds == 0L && it.netTypeSeconds.isEmpty() })
    }

    // ---- Days ----------------------------------------------------------------------------------

    @Test
    fun dayWithAClockChangeHasItsRealLength() {
        val newYork = ZoneId.of("America/New_York")
        assertEquals(23 * HOUR, TimelineRepository.dayRange(LocalDate.of(2026, 3, 8), newYork).durationMs)
        assertEquals(25 * HOUR, TimelineRepository.dayRange(LocalDate.of(2026, 11, 1), newYork).durationMs)
        assertEquals(DAY, TimelineRepository.dayRange(today, utc).durationMs)
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
