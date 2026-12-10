package dev.nightjar.mast.store.read.range

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.fake.FakeStore
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType

class RangeSummaryQueryTest {

    private var zone: ZoneId = ZoneOffset.UTC
    private val from: LocalDate = LocalDate.of(2026, 11, 10)
    private val store = FakeStore()
    private var now: Long = dayMs(LocalDate.of(2026, 11, 30))
    private var txn = 0

    private val slots = HashMap<Long, Int>()

    private val query = RangeSummaryQuery(
        store.timelineDao,
        store.cellDao,
        store.journalDao,
        { now },
        { zone },
        { simId -> slots[simId]?.let { SimSlot(it) } },
    )

    private fun dayMs(day: LocalDate, hour: Int = 0): Long =
        day.atStartOfDay(zone).toInstant().toEpochMilli() + hour * HOUR

    private suspend fun sim(n: Int): Long =
        store.eventDao.upsertSim(SimRow(iccidHash = "hash-$n", chipColor = "sim_a", firstSeenMs = 0, lastSeenMs = 0))

    private suspend fun span(simId: Long, startMs: Long, endMs: Long?, netType: String, nrState: String? = null) {
        store.sampleDao.insertSpan(NetTypeSpanRow(simId = simId, startMs = startMs, endMs = endMs, netType = netType, nrState = nrState))
    }

    private suspend fun incident(openedMs: Long, verdict: Int) {
        store.incidentDao.insertIncident(
            IncidentRow(
                kind = "forced_2g",
                verdict = verdict,
                verdictMax = verdict,
                verdictPreGate = verdict,
                state = "closed",
                signatureHash = "sig-$openedMs-$verdict",
                openedMs = openedMs,
                lastMs = openedMs + MINUTE,
                closedMs = openedMs + MINUTE,
                ruleVersion = "1",
            ),
        )
    }

    private suspend fun gap(startMs: Long, endMs: Long?, simId: Long? = null) {
        store.modemHealthDao.insertGap(MonitoringGapRow(startMs = startMs, endMs = endMs, cause = "reboot", simId = simId))
    }

    private suspend fun change(begunMs: Long, state: String, trigger: String = "preset") {
        txn++
        store.journalDao.begin(
            JournalRow(
                txnId = txn.toString(),
                featureId = "feature_x",
                actionId = "action_x",
                mechanism = "framework",
                target = "target",
                state = state,
                trigger = trigger,
                begunMs = begunMs,
            ),
        )
    }

    private suspend fun cell(cid: Long, firstSeenMs: Long) {
        val key = CellKeys.global("lte", "001", "01", 1, cid)
        store.cellDao.upsertCell(CellRow(cellKey = key, netType = "lte", firstSeenMs = firstSeenMs, lastSeenMs = firstSeenMs + HOUR))
    }

    @Test
    fun anEmptyStoreGivesDaysThatWereNotMonitoredAndNoPreviousTotals() = runTest {
        val summary = query.summary(from, 3)
        assertEquals(from, summary.from)
        assertEquals(3, summary.days.size)
        assertTrue(summary.days.none { it.monitored })
        assertEquals(0, summary.totals.incidents)
        assertEquals(0L, summary.totals.blindMs)
        assertTrue(summary.totals.timeOnNetwork.isEmpty())
        assertNull(summary.previous)
    }

    @Test
    fun aSpanMakesItsDaysMonitoredAndGivesTheTimeOnTheNetwork() = runTest {
        val a = sim(0)
        span(a, dayMs(from.plusDays(1), 6), dayMs(from.plusDays(1), 18), "lte")
        val summary = query.summary(from, 3)
        assertEquals(listOf(false, true, false), summary.days.map { it.monitored })
        assertEquals(listOf(NetType.NET_TYPE_LTE), summary.days[1].timeOnNetwork.map { it.netType })
        assertEquals(12 * HOUR, summary.days[1].timeOnNetwork.single().durationMs)
        assertEquals(12 * HOUR, summary.totals.timeOnNetwork.single().durationMs)
    }

    @Test
    fun aSpanOverSeveralDaysIsSplitAtMidnight() = runTest {
        val a = sim(0)
        span(a, dayMs(from, 20), dayMs(from.plusDays(2), 4), "nr", nrState = "sa")
        val summary = query.summary(from, 3)
        assertEquals(listOf(4 * HOUR, 24 * HOUR, 4 * HOUR), summary.days.map { it.timeOnNetwork.single().durationMs })
        assertEquals(NetType.NET_TYPE_NR_SA, summary.days[0].timeOnNetwork.single().netType)
        assertEquals(32 * HOUR, summary.totals.timeOnNetwork.single().durationMs)
    }

    @Test
    fun anOpenSpanEndsAtNowAndNothingAfterNowCounts() = runTest {
        val a = sim(0)
        now = dayMs(from.plusDays(1), 12)
        span(a, dayMs(from, 0), null, "lte")
        val summary = query.summary(from, 3)
        assertEquals(listOf(24 * HOUR, 12 * HOUR), summary.days.take(2).map { it.timeOnNetwork.single().durationMs })
        assertTrue(summary.days[2].timeOnNetwork.isEmpty())
        assertFalse(summary.days[2].monitored)
    }

    @Test
    fun theTimeOfTwoSimsStaysApartForEachSlot() = runTest {
        val a = sim(0)
        val b = sim(1)
        slots[a] = 0
        slots[b] = 1
        span(a, dayMs(from, 0), dayMs(from, 10), "lte")
        span(b, dayMs(from, 0), dayMs(from, 4), "lte")
        val summary = query.summary(from, 2)
        val day = summary.days[0].timeOnNetwork.associate { (it.sim to it.netType) to it.durationMs }
        assertEquals(10 * HOUR, day[SimSlot(0) to NetType.NET_TYPE_LTE])
        assertEquals(4 * HOUR, day[SimSlot(1) to NetType.NET_TYPE_LTE])
        assertEquals(2, summary.days[0].timeOnNetwork.size)
        val total = summary.totals.timeOnNetwork.associate { (it.sim to it.netType) to it.durationMs }
        assertEquals(10 * HOUR, total[SimSlot(0) to NetType.NET_TYPE_LTE])
        assertEquals(4 * HOUR, total[SimSlot(1) to NetType.NET_TYPE_LTE])
        assertEquals(2, summary.totals.timeOnNetwork.size)
    }

    @Test
    fun theTimeOfTwoSimsWithNoSlotIsSharedAndNoServiceIsNotANetwork() = runTest {
        val a = sim(0)
        val b = sim(1)
        span(a, dayMs(from, 0), dayMs(from, 10), "lte")
        span(b, dayMs(from, 0), dayMs(from, 4), "gsm")
        span(b, dayMs(from, 4), dayMs(from, 8), "none")
        val types = query.summary(from, 2).days[0].timeOnNetwork.associate { it.netType to it.durationMs }
        assertEquals(10 * HOUR, types[NetType.NET_TYPE_LTE])
        assertEquals(4 * HOUR, types[NetType.NET_TYPE_GSM])
        assertEquals(2, types.size)
    }

    @Test
    fun theStrongestVerdictAndTheCountOfTheAlertsThatStartedOnTheDay() = runTest {
        val a = sim(0)
        span(a, dayMs(from, 0), null, "lte")
        incident(dayMs(from.plusDays(1), 3), 0)
        incident(dayMs(from.plusDays(1), 5), 2)
        incident(dayMs(from.plusDays(1), 7), 1)
        val summary = query.summary(from, 3)
        assertNull(summary.days[0].verdict)
        assertEquals(0, summary.days[0].incidentCount)
        assertEquals(Verdict.LIKELY_ATTACK, summary.days[1].verdict)
        assertEquals(2, summary.days[1].incidentCount)
        assertEquals(2, summary.totals.incidents)
    }

    @Test
    fun anIncidentThatStartedBeforeTheRangeIsNotCounted() = runTest {
        val a = sim(0)
        span(a, dayMs(from.minusDays(2), 0), null, "lte")
        incident(dayMs(from.minusDays(1), 23), 1)
        val summary = query.summary(from, 2)
        assertEquals(0, summary.totals.incidents)
        assertEquals(1, summary.previous?.incidents)
    }

    @Test
    fun anIncidentProvesMonitoringOnItsDay() = runTest {
        incident(dayMs(from, 3), 1)
        val day = query.summary(from, 1).days.single()
        assertTrue(day.monitored)
        assertEquals(Verdict.WORTH_A_LOOK, day.verdict)
        assertEquals(1, day.incidentCount)
    }

    @Test
    fun anInfoIncidentProvesMonitoringButIsNotCounted() = runTest {
        incident(dayMs(from, 3), 0)
        val summary = query.summary(from, 1)
        val day = summary.days.single()
        assertTrue(day.monitored)
        assertNull(day.verdict)
        assertEquals(0, day.incidentCount)
        assertEquals(0, summary.totals.incidents)
    }

    @Test
    fun aGapThatCoversTheWholeDayMakesItNotMonitoredAndCountsAsBlindTime() = runTest {
        val a = sim(0)
        span(a, dayMs(from, 0), dayMs(from.plusDays(2), 0), "lte")
        gap(dayMs(from.plusDays(1), 0), dayMs(from.plusDays(2), 0))
        val summary = query.summary(from, 3)
        assertEquals(listOf(true, false, false), summary.days.map { it.monitored })
        assertEquals(24 * HOUR, summary.totals.blindMs)
    }

    @Test
    fun aGapOfOneSimDoesNotHideTheDataOfTheOtherSim() = runTest {
        val a = sim(0)
        val b = sim(1)
        span(a, dayMs(from, 0), dayMs(from.plusDays(1), 0), "lte")
        span(b, dayMs(from, 0), dayMs(from.plusDays(1), 0), "gsm")
        gap(dayMs(from, 0), dayMs(from.plusDays(1), 0), simId = a)
        assertTrue(query.summary(from, 1).days.single().monitored)
    }

    @Test
    fun overlappingGapsCountEachMomentOnce() = runTest {
        gap(dayMs(from, 1), dayMs(from, 5))
        gap(dayMs(from, 3), dayMs(from, 6))
        assertEquals(5 * HOUR, query.summary(from, 1).totals.blindMs)
    }

    @Test
    fun anOpenGapEndsAtNow() = runTest {
        now = dayMs(from, 10)
        gap(dayMs(from, 4), null)
        assertEquals(6 * HOUR, query.summary(from, 2).totals.blindMs)
    }

    @Test
    fun onlyChangesThatTookEffectAreCountedAndResearchIsLeftOut() = runTest {
        change(dayMs(from, 1), "committed")
        change(dayMs(from, 2), "reverted")
        change(dayMs(from, 3), "failed")
        change(dayMs(from, 4), "aborted")
        change(dayMs(from, 5), "begun")
        change(dayMs(from, 6), "committed", trigger = "research")
        change(dayMs(from.plusDays(1), 1), "committed", trigger = "lockdown")
        val summary = query.summary(from, 2)
        assertEquals(listOf(2, 1), summary.days.map { it.changeCount })
        assertEquals(3, summary.totals.changes)
    }

    @Test
    fun aChangeJustBeforeTheRangeBelongsToThePreviousTotals() = runTest {
        change(dayMs(from, 0) - 1, "committed")
        val summary = query.summary(from, 1)
        assertEquals(0, summary.totals.changes)
    }

    @Test
    fun newCellsAreCountedOnTheDayOfTheirFirstSighting() = runTest {
        cell(1, dayMs(from, 2))
        cell(2, dayMs(from, 22))
        cell(3, dayMs(from.plusDays(2), 1))
        cell(4, dayMs(from.plusDays(3), 1))
        val summary = query.summary(from, 3)
        assertEquals(listOf(2, 0, 1), summary.days.map { it.newCells })
        assertEquals(3, summary.totals.newCells)
    }

    @Test
    fun thePreviousTotalsCoverTheSameNumberOfDaysBeforeTheRange() = runTest {
        val a = sim(0)
        span(a, dayMs(from.minusDays(3), 0), dayMs(from.minusDays(3), 6), "gsm")
        incident(dayMs(from.minusDays(2), 1), 1)
        change(dayMs(from.minusDays(1), 1), "committed")
        cell(9, dayMs(from.minusDays(1), 5))
        val summary = query.summary(from, 3)
        val previous = assertNotNull(summary.previous)
        assertEquals(1, previous.incidents)
        assertEquals(1, previous.changes)
        assertEquals(1, previous.newCells)
        assertEquals(6 * HOUR, previous.timeOnNetwork.single().durationMs)
        assertEquals(NetType.NET_TYPE_GSM, previous.timeOnNetwork.single().netType)
    }

    @Test
    fun thePreviousTotalsAreNullWhenNoPreviousDayWasMonitored() = runTest {
        val a = sim(0)
        span(a, dayMs(from, 0), null, "lte")
        assertNull(query.summary(from, 3).previous)
    }

    @Test
    fun daysFollowTheTimeZone() = runTest {
        zone = ZoneOffset.ofHoursMinutes(5, 30)
        val a = sim(0)
        span(a, dayMs(from, 0), null, "lte")
        // 01:30 local time on the first day.
        incident(dayMs(from, 1) + 30 * MINUTE, 1)
        val summary = query.summary(from, 2)
        assertEquals(1, summary.days[0].incidentCount)
        assertEquals(0, summary.days[1].incidentCount)
    }

    @Test
    fun aDayWithAClockChangeHas23Hours() = runTest {
        zone = ZoneId.of("Europe/Berlin")
        val dstDay = LocalDate.of(2026, 3, 29)
        now = dayMs(LocalDate.of(2026, 4, 5))
        val a = sim(0)
        span(a, dayMs(dstDay, 0), dayMs(dstDay.plusDays(1), 0), "lte")
        val day = query.summary(dstDay, 1).days.single()
        assertEquals(23 * HOUR, day.timeOnNetwork.single().durationMs)
    }

    @Test
    fun theNumberOfDaysIsChecked() = runTest {
        assertFailsWith<IllegalArgumentException> { query.summary(from, 0) }
        assertFailsWith<IllegalArgumentException> { query.summary(from, 367) }
        assertEquals(366, query.summary(from, 366).days.size)
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
