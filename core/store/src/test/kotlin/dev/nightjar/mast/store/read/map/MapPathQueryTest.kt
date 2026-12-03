package dev.nightjar.mast.store.read.map

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.read.MapPathLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType

class MapPathQueryTest {

    private val store = FakeStore()
    private var now: Long = 40 * DAY
    private var location = true
    private var order: List<Long> = emptyList()
    private val slotIds = HashMap<Int, Long>()

    private val directory = object : MapSimDirectory {
        override suspend fun simId(slot: SimSlot, atMs: Long): Long? = slotIds[slot.index]
        override suspend fun simIds(): List<Long> = order
        override suspend fun slotOf(simId: Long): SimSlot? =
            slotIds.entries.firstOrNull { it.value == simId }?.let { SimSlot(it.key) }
    }

    private val query = MapPathQuery(store.locationDao, store.sampleDao, directory, { now }, { location })

    private suspend fun sim(slot: Int): Long {
        val id = store.eventDao.upsertSim(SimRow(iccidHash = "hash-$slot", chipColor = "sim_a", firstSeenMs = 0, lastSeenMs = 0))
        slotIds[slot] = id
        order = order + id
        return id
    }

    private suspend fun fix(tsMs: Long, lat: Double = 52.52, lon: Double = 13.405, accM: Double? = 10.0) {
        store.locationDao.insertFixes(
            listOf(LocationFixRow(tsMs = tsMs, lat = lat, lon = lon, accM = accM, provider = "gps", moving = true)),
        )
    }

    private suspend fun span(
        simId: Long,
        startMs: Long,
        endMs: Long?,
        netType: String,
        cipher: String? = null,
        nrState: String? = null,
        cellKey: String? = null,
    ) {
        store.sampleDao.insertSpan(
            NetTypeSpanRow(simId = simId, startMs = startMs, endMs = endMs, netType = netType, nrState = nrState, cipher = cipher, cellKey = cellKey),
        )
    }

    private suspend fun sample(simId: Long, tsMs: Long, netType: String, cellKey: String?) {
        store.sampleDao.insertSamples(listOf(CellSampleRow(tsMs = tsMs, simId = simId, netType = netType, cellKey = cellKey, screenOn = true)))
    }

    // ---- Path ----------------------------------------------------------------------------------

    @Test
    fun aFixJoinsTheNetworkTypeAndTheCipherOfTheSpanThatHoldsIt() = runTest {
        val a = sim(0)
        span(a, 0, 10 * HOUR, "lte", cipher = "on")
        span(a, 10 * HOUR, null, "gsm", cipher = "off")
        fix(5 * HOUR)
        fix(11 * HOUR)
        val path = query.path(TimeSpan(0, 12 * HOUR), null)
        assertEquals(2, path.points.size)
        assertEquals(NetType.NET_TYPE_LTE, path.points[0].netType)
        assertEquals(true, path.points[0].encrypted)
        assertEquals(NetType.NET_TYPE_GSM, path.points[1].netType)
        assertEquals(false, path.points[1].encrypted)
        assertFalse(path.thinned)
        assertTrue(path.locationAvailable)
    }

    @Test
    fun aCipherThatNightJarDidNotSeeIsNull() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte", cipher = "unknown")
        fix(HOUR)
        assertNull(query.path(TimeSpan(0, 2 * HOUR), null).points.single().encrypted)
    }

    @Test
    fun aFixWithNoSpanOrInANoServiceSpanIsLeftOut() = runTest {
        val a = sim(0)
        span(a, HOUR, 2 * HOUR, "lte")
        span(a, 2 * HOUR, 3 * HOUR, "none")
        fix(30 * MINUTE)
        fix(90 * MINUTE)
        fix(150 * MINUTE)
        fix(4 * HOUR)
        val path = query.path(TimeSpan(0, 5 * HOUR), null)
        assertEquals(listOf(90 * MINUTE), path.points.map { it.atMs })
    }

    @Test
    fun aSpanIncludesItsStartAndExcludesItsEnd() = runTest {
        val a = sim(0)
        span(a, HOUR, 2 * HOUR, "lte")
        fix(HOUR)
        fix(2 * HOUR)
        assertEquals(listOf(HOUR), query.path(TimeSpan(0, 3 * HOUR), null).points.map { it.atMs })
    }

    @Test
    fun nrWithTheNsaStateIsFiveGNsaAndOtherwiseFiveGSa() = runTest {
        val a = sim(0)
        span(a, 0, HOUR, "nr", nrState = "nsa")
        span(a, HOUR, null, "nr", nrState = "sa")
        fix(30 * MINUTE)
        fix(90 * MINUTE)
        val types = query.path(TimeSpan(0, 2 * HOUR), null).points.map { it.netType }
        assertEquals(listOf(NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA), types)
    }

    @Test
    fun thePathOfThePhoneTakesTheNetworkTypeOfTheFirstSimThatHasAState() = runTest {
        val data = sim(0)
        val other = sim(1)
        order = listOf(other, data)
        span(data, 0, 2 * HOUR, "lte")
        span(other, HOUR, 2 * HOUR, "gsm")
        fix(30 * MINUTE)
        fix(90 * MINUTE)
        val types = query.path(TimeSpan(0, 3 * HOUR), null).points.map { it.netType }
        // The first SIM in the order has no state at 00:30, so the second one answers. Then the
        // first SIM answers.
        assertEquals(listOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM), types)
    }

    @Test
    fun aPathForOneSimUsesOnlyThatSim() = runTest {
        val a = sim(0)
        val b = sim(1)
        span(a, 0, null, "lte")
        span(b, 0, null, "gsm")
        fix(HOUR)
        val points = query.path(TimeSpan(0, 2 * HOUR), SimSlot(1)).points
        assertEquals(listOf(NetType.NET_TYPE_GSM), points.map { it.netType })
    }

    @Test
    fun aSlotWithNoSimRowGivesAnEmptyPath() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR)
        val path = query.path(TimeSpan(0, 2 * HOUR), SimSlot(1))
        assertTrue(path.points.isEmpty())
        assertTrue(path.locationAvailable)
    }

    @Test
    fun theDeviceIsRefused() = runTest {
        assertFailsWith<IllegalArgumentException> { query.path(TimeSpan(0, HOUR), SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { query.hexes(TimeSpan(0, HOUR), SimSlot.DEVICE) }
    }

    @Test
    fun withNoLocationAccessThePathIsEmptyAndSaysSo() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR)
        location = false
        val path = query.path(TimeSpan(0, 2 * HOUR), null)
        assertTrue(path.points.isEmpty())
        assertFalse(path.locationAvailable)
        assertTrue(query.hexes(TimeSpan(0, 2 * HOUR), null).cells.isEmpty())
    }

    @Test
    fun aFixWithAPoorAccuracyIsLeftOutAndOneWithNoAccuracyStays() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR, accM = 900.0)
        fix(2 * HOUR, accM = null)
        fix(3 * HOUR, accM = 500.0)
        val times = query.path(TimeSpan(0, 4 * HOUR), null).points.map { it.atMs }
        assertEquals(listOf(2 * HOUR, 3 * HOUR), times)
    }

    @Test
    fun theServingCellComesFromTheSpanOrFromTheNewestSampleOfTheSpan() = runTest {
        val a = sim(0)
        val spanCell = CellKeys.global("lte", "001", "01", 7, 100)
        val sampleCell = CellKeys.global("lte", "001", "01", 7, 200)
        span(a, 0, HOUR, "lte", cellKey = spanCell)
        span(a, HOUR, 3 * HOUR, "lte")
        sample(a, HOUR + MINUTE, "lte", sampleCell)
        fix(30 * MINUTE)
        fix(HOUR + 30 * MINUTE)
        // Before any sample of the second span the cell is not known.
        fix(HOUR + 30 * SECOND)
        val cells = query.path(TimeSpan(0, 3 * HOUR), null).points.map { it.cellKey }
        assertEquals(listOf(spanCell, null, sampleCell), cells)
    }

    @Test
    fun aSampleOfAnEarlierSpanIsNotTheCellOfALaterSpan() = runTest {
        val a = sim(0)
        val old = CellKeys.global("lte", "001", "01", 7, 100)
        span(a, 0, HOUR, "lte")
        span(a, 2 * HOUR, null, "lte")
        sample(a, 30 * MINUTE, "lte", old)
        fix(3 * HOUR)
        assertNull(query.path(TimeSpan(0, 4 * HOUR), null).points.single().cellKey)
    }

    @Test
    fun aDayOfSamplesIsNeverReadToJoinTheFixes() = runTest {
        val a = sim(0)
        val named = CellKeys.global("lte", "001", "01", 7, 100)
        val sampled = CellKeys.global("lte", "001", "01", 7, 200)
        span(a, 0, HOUR, "lte", cellKey = named)
        span(a, HOUR, 6 * HOUR, "lte")
        // A day of 1 Hz samples: the join needs only the newest one before each fix.
        for (n in 0 until 3_000) sample(a, HOUR + n * SECOND, "lte", sampled)
        fix(30 * MINUTE)
        fix(HOUR + 20 * MINUTE)
        fix(HOUR + 40 * MINUTE)
        val delegate = store.sampleDao
        var reads = 0
        val counting = object : SampleDao by delegate {
            override suspend fun samples(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRow> {
                reads++
                return delegate.samples(simId, fromMs, toMs)
            }
        }
        val counted = MapPathQuery(store.locationDao, counting, directory, { now }, { location })

        val cells = counted.path(TimeSpan(0, 6 * HOUR), null).points.map { it.cellKey }

        assertEquals(listOf(named, sampled, sampled), cells)
        assertEquals(0, reads)
    }

    @Test
    fun theReadCoversSeveralDaysInTimeOrder() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        for (d in 0 until 5) fix(d * DAY + HOUR)
        val times = query.path(TimeSpan(0, 5 * DAY), null).points.map { it.atMs }
        assertEquals((0 until 5).map { it * DAY + HOUR }, times)
    }

    @Test
    fun morePointsThanTheLimitAreThinnedEvenlyAndTheFirstAndLastStay() {
        val points = (0 until 12_000).toList()
        val thin = MapPathQuery.thin(points, MapPathLimits.MAX_POINTS)
        assertEquals(MapPathLimits.MAX_POINTS, thin.size)
        assertEquals(0, thin.first())
        assertEquals(11_999, thin.last())
        assertTrue(thin.zipWithNext().all { (x, y) -> y > x })
        assertEquals(points, MapPathQuery.thin(points, 20_000))
    }

    @Test
    fun aPathOverTheLimitSetsTheThinnedFlag() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        store.locationDao.insertFixes(
            (0 until MapPathLimits.MAX_POINTS + 50).map {
                LocationFixRow(tsMs = it * 1000L, lat = 52.5, lon = 13.4, accM = 5.0, provider = "gps", moving = true)
            },
        )
        val path = query.path(TimeSpan(0, DAY), null)
        assertEquals(MapPathLimits.MAX_POINTS, path.points.size)
        assertTrue(path.thinned)
    }

    // ---- Hex layer -----------------------------------------------------------------------------

    @Test
    fun theHexLayerCountsTheTimeBetweenFixesOnTheNetworkTypeOfTheFirstFix() = runTest {
        val a = sim(0)
        span(a, 0, 5 * HOUR, "lte")
        span(a, 5 * HOUR, null, "gsm")
        fix(HOUR)
        fix(HOUR + 4 * MINUTE)
        fix(HOUR + 6 * MINUTE)
        val layer = query.hexes(TimeSpan(0, 2 * HOUR), null)
        val cell = layer.cells.single()
        assertEquals(1, cell.timeByNetType.size)
        assertEquals(NetType.NET_TYPE_LTE, cell.timeByNetType.single().netType)
        // 4 min + 2 min, then the last fix counts to the end of the range, at most 10 minutes.
        assertEquals(6 * MINUTE + 10 * MINUTE, cell.timeByNetType.single().durationMs)
    }

    @Test
    fun aLongGapBetweenFixesCountsForAtMostTenMinutes() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR)
        fix(5 * HOUR)
        val time = query.hexes(TimeSpan(0, 5 * HOUR + 1), null).cells.single().timeByNetType.single().durationMs
        // The first fix counts 10 minutes, not 4 hours. The last fix counts the 1 ms to the range end.
        assertEquals(10 * MINUTE + 1, time)
    }

    @Test
    fun theTimeStopsAtTheEndOfTheSpanThatHeldTheFix() = runTest {
        val a = sim(0)
        span(a, 0, HOUR + 2 * MINUTE, "lte")
        fix(HOUR)
        fix(HOUR + 8 * MINUTE)
        val time = query.hexes(TimeSpan(0, 3 * HOUR), null).cells.single().timeByNetType.single().durationMs
        // The second fix is in no span. The first one counts only to the end of its span.
        assertEquals(2 * MINUTE, time)
    }

    @Test
    fun theTimeOfTwoSimsIsCountedForEachSim() = runTest {
        val a = sim(0)
        val b = sim(1)
        span(a, 0, null, "lte")
        span(b, 0, null, "gsm")
        fix(HOUR)
        fix(HOUR + 2 * MINUTE)
        val cell = query.hexes(TimeSpan(0, HOUR + 2 * MINUTE), null).cells.single()
        val bySim = cell.timeByNetType.associate { (it.sim to it.netType) to it.durationMs }
        assertEquals(2 * MINUTE, bySim[SimSlot(0) to NetType.NET_TYPE_LTE])
        assertEquals(2 * MINUTE, bySim[SimSlot(1) to NetType.NET_TYPE_GSM])
        assertEquals(2, cell.timeByNetType.size)
    }

    @Test
    fun theSameTypeOnTwoSimsIsTwoEntriesNeverOneSum() = runTest {
        val a = sim(0)
        val b = sim(1)
        span(a, 0, null, "lte")
        span(b, 0, null, "lte")
        fix(HOUR)
        fix(HOUR + 2 * MINUTE)
        val cell = query.hexes(TimeSpan(0, HOUR + 2 * MINUTE), null).cells.single()
        assertEquals(listOf(SimSlot(0), SimSlot(1)), cell.timeByNetType.map { it.sim })
        assertTrue(cell.timeByNetType.all { it.durationMs == 2 * MINUTE })
    }

    @Test
    fun aHexCellCarriesItsCentreAndSixCorners() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR, lat = 52.52, lon = 13.40)
        fix(HOUR + 2 * MINUTE, lat = 52.52, lon = 13.40)
        val cell = query.hexes(TimeSpan(0, HOUR + 2 * MINUTE), null).cells.single()
        assertEquals(6, cell.corners.size)
        assertTrue(kotlin.math.abs(cell.centre.lat - 52.52) < 0.01)
        assertTrue(kotlin.math.abs(cell.centre.lon - 13.40) < 0.02)
        val centre = HexGrid.centerOf(cell.gridIndex)
        assertEquals(centre.lat, cell.centre.lat)
        assertEquals(centre.lon, cell.centre.lon)
    }

    @Test
    fun aHexLayerForOneSimUsesOnlyThatSim() = runTest {
        val a = sim(0)
        val b = sim(1)
        span(a, 0, null, "lte")
        span(b, 0, null, "gsm")
        fix(HOUR)
        fix(HOUR + 2 * MINUTE)
        val cell = query.hexes(TimeSpan(0, HOUR + 2 * MINUTE), SimSlot(1)).cells.single()
        assertEquals(listOf(NetType.NET_TYPE_GSM), cell.timeByNetType.map { it.netType })
    }

    @Test
    fun fixesFarApartLandInSeparateCells() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR, lat = 52.52, lon = 13.40)
        fix(HOUR + 2 * MINUTE, lat = 52.52, lon = 13.60)
        fix(HOUR + 4 * MINUTE, lat = 52.52, lon = 13.40)
        val layer = query.hexes(TimeSpan(0, 2 * HOUR), null)
        assertEquals(2, layer.cells.size)
        assertEquals(layer.cells.map { it.gridIndex }.toSet().size, layer.cells.size)
        assertFalse(layer.thinned)
    }

    @Test
    fun aMonthOfFixesIsReadDayByDay() = runTest {
        val a = sim(0)
        span(a, 0, null, "lte")
        for (d in 0 until 30) {
            fix(d * DAY + HOUR)
            fix(d * DAY + HOUR + MINUTE)
        }
        val layer = query.hexes(TimeSpan(0, 30 * DAY), null)
        val time = layer.cells.single().timeByNetType.single().durationMs
        // Each day: one minute between the two fixes, then the second fix counts 10 minutes (the next
        // fix is a day away). The last fix of the range counts 10 minutes as well.
        assertEquals(30 * 11 * MINUTE, time)
    }

    @Test
    fun noFixesGiveAnEmptyLayer() = runTest {
        sim(0)
        assertTrue(query.hexes(TimeSpan(0, DAY), null).cells.isEmpty())
        assertTrue(query.path(TimeSpan(0, DAY), null).points.isEmpty())
    }

    @Test
    fun noKnownSimGivesAnEmptyLayerAndPath() = runTest {
        fix(HOUR)
        assertTrue(query.hexes(TimeSpan(0, DAY), null).cells.isEmpty())
        assertTrue(query.path(TimeSpan(0, DAY), null).points.isEmpty())
    }

    @Test
    fun aSpanAtTheBorderOfTwoDaysIsJoinedOnBothDays() = runTest {
        val a = sim(0)
        span(a, DAY - HOUR, DAY + HOUR, "lte")
        fix(DAY - MINUTE)
        fix(DAY + MINUTE)
        assertEquals(2, query.path(TimeSpan(0, 2 * DAY), null).points.size)
    }

    // ---- Live reads of an open span --------------------------------------------------------------

    private val fixReads = ArrayList<Long>()

    private val countingLocations = object : LocationDao by store.locationDao {
        override suspend fun fixes(fromMs: Long, toMs: Long): List<LocationFixRow> {
            fixReads += fromMs
            return store.locationDao.fixes(fromMs, toMs)
        }
    }

    private val liveQuery = MapPathQuery(countingLocations, store.sampleDao, directory, { now }, { location })

    @Test
    fun aLivePathAppendsOnlyTheFixesAfterTheNewestFixItHolds() = runTest {
        now = 3 * HOUR
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR)
        val live = liveQuery.livePath(TimeSpan(0, DAY), null)
        val first = live.read()
        assertEquals(listOf(HOUR), first.points.map { it.atMs })
        fixReads.clear()
        fix(2 * HOUR)
        assertEquals(listOf(HOUR, 2 * HOUR), live.read().points.map { it.atMs })
        // A path already given out does not change: a collector compares it with the next one.
        assertEquals(listOf(HOUR), first.points.map { it.atMs })
        // The second read starts after the fix that the first read held, not at the span start.
        assertEquals(listOf(HOUR + 1), fixReads)
    }

    @Test
    fun aLivePathGivesTheSameObjectWhenNoFixCame() = runTest {
        now = 3 * HOUR
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR)
        val live = liveQuery.livePath(TimeSpan(0, DAY), null)
        val first = live.read()
        assertSame(first, live.read())
    }

    @Test
    fun aFixThatDoesNotJoinMovesTheReadPointOn() = runTest {
        now = 5 * HOUR
        val a = sim(0)
        span(a, 0, HOUR, "lte")
        fix(30 * MINUTE)
        fix(2 * HOUR)
        val live = liveQuery.livePath(TimeSpan(0, DAY), null)
        assertEquals(1, live.read().points.size)
        fixReads.clear()
        live.read()
        // The fix at 2 h is in no span. The next read does not read it again.
        assertEquals(listOf(2 * HOUR + 1), fixReads)
    }

    @Test
    fun aLivePathReadsTheWholeSpanAgainOnANewDayAndWhenTheSimsChange() = runTest {
        now = 3 * HOUR
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR)
        val live = liveQuery.livePath(TimeSpan(0, 2 * DAY), null)
        live.read()
        fixReads.clear()
        now = DAY + HOUR
        live.read()
        assertEquals(0L, fixReads.first())
        fixReads.clear()
        val b = sim(1)
        span(b, 0, null, "gsm")
        live.read()
        assertEquals(0L, fixReads.first())
    }

    @Test
    fun aLivePathWithNoLocationAccessIsEmptyAndReadsAllWhenAccessComesBack() = runTest {
        now = 3 * HOUR
        val a = sim(0)
        span(a, 0, null, "lte")
        fix(HOUR)
        val live = liveQuery.livePath(TimeSpan(0, DAY), null)
        live.read()
        location = false
        val none = live.read()
        assertFalse(none.locationAvailable)
        assertTrue(none.points.isEmpty())
        location = true
        fix(2 * HOUR)
        fixReads.clear()
        assertEquals(listOf(HOUR, 2 * HOUR), live.read().points.map { it.atMs })
        assertEquals(0L, fixReads.first())
    }

    @Test
    fun liveHexesMatchAFullReadAfterAppends() = runTest {
        now = 2 * HOUR
        val a = sim(0)
        val b = sim(1)
        span(a, 0, null, "lte")
        span(b, 0, null, "gsm")
        fix(HOUR)
        val span = TimeSpan(0, DAY)
        val live = liveQuery.liveHexes(span, null)
        live.read()
        fix(HOUR + 3 * MINUTE, lon = 13.60)
        fix(HOUR + 5 * MINUTE)
        now = HOUR + 7 * MINUTE
        assertEquals(liveQuery.hexes(span, null), live.read())
    }

    @Test
    fun theTimeOfTheLastFixStopsWhenItsSpanEndsBetweenLiveReads() = runTest {
        now = HOUR + MINUTE
        val a = sim(0)
        val id = store.sampleDao.insertSpan(NetTypeSpanRow(simId = a, startMs = 0, endMs = null, netType = "lte"))
        fix(HOUR)
        val live = liveQuery.liveHexes(TimeSpan(0, DAY), null)
        assertEquals(MINUTE, live.read().cells.single().timeByNetType.single().durationMs)
        store.sampleDao.closeSpan(id, HOUR + 2 * MINUTE)
        now = HOUR + 8 * MINUTE
        assertEquals(2 * MINUTE, live.read().cells.single().timeByNetType.single().durationMs)
    }

    @Test
    fun aHalvedPathKeepsAnEvenSpacing() {
        val builder = MapPathQuery.PathBuilder()
        val count = 2 * MapPathQuery.MAX_COLLECTED + 7
        for (i in 0 until count) {
            builder.add(
                JoinedFix(
                    tsMs = i.toLong(),
                    lat = 52.5,
                    lon = 13.4,
                    simId = 1,
                    netType = NetType.NET_TYPE_LTE,
                    encrypted = null,
                    cellKey = null,
                    untilMs = Long.MAX_VALUE,
                ),
            )
        }
        val path = builder.snapshot(TimeSpan(0, count.toLong()))
        assertTrue(path.thinned)
        val steps = path.points.zipWithNext { x, y -> y.atMs - x.atMs }.toSet()
        // Only the final even thinning to the point limit varies the step, by one point of 50 000.
        assertTrue(steps.max() - steps.min() <= steps.min() / 4, "Steps: $steps")
    }

    private companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
