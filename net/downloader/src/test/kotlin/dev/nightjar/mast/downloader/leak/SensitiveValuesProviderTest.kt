package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.fake.FakeCellDao
import dev.nightjar.mast.store.api.fake.FakeLocationDao
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SensitiveValuesProviderTest {

    private val now = 1_700_000_000_000L
    private var mono = 50_000L

    private class CountingIdentifiers(var values: DeviceIdentifierValues = testIdentifiers) : DeviceIdentifiers {
        var calls = 0
        var failWith: Exception? = null

        override suspend fun current(): DeviceIdentifierValues {
            calls++
            failWith?.let { throw it }
            return values
        }
    }

    private val cells = FakeCellDao()
    private val fixes = FakeLocationDao()
    private val ids = CountingIdentifiers()

    private fun provider(
        maxCells: Int = SensitiveValuesProvider.MAX_CELLS,
        maxFixes: Int = SensitiveValuesProvider.MAX_FIXES,
    ) = SensitiveValuesProvider(
        cells = cells,
        locations = fixes,
        identifiers = ids,
        wallMs = { now },
        monoMs = { mono },
        maxCells = maxCells,
        maxFixes = maxFixes,
    )

    private fun fix(tsMs: Long, lat: Double, lon: Double) =
        LocationFixRow(tsMs = tsMs, lat = lat, lon = lon, provider = "gps", moving = false)

    @Test
    fun noSnapshotBeforeTheFirstBuild() {
        val p = provider()
        assertNull(p.snapshot())
        assertFailsWith<IllegalStateException> { p.current() }
    }

    @Test
    fun buildReadsCellsOfThirtyDaysAndFixesOfSevenDays() = runTest {
        cells.upsertCell(testCell(lastSeenMs = now - DAY_MS))
        cells.upsertCell(
            testCell(lastSeenMs = now - 31 * DAY_MS, key = "lte:001-01:9:777777", cid = 777_777L, tacLac = 9),
        )
        fixes.insertFixes(listOf(fix(now - DAY_MS, FIX_LAT, FIX_LON), fix(now - 8 * DAY_MS, 20.5, 40.5)))

        val set = provider().refresh()

        assertEquals(LeakKind.CellId, set.decimal["123456"])
        assertEquals(LeakKind.CellId, set.hex["1e240"])
        assertEquals(LeakKind.AreaCode, set.decimal["4011"])
        assertNull(set.decimal["777777"], "a cell older than 30 days is not sensitive")
        assertTrue(CELL_KEY in set.cellKeys)
        assertTrue(("271" to "1300") in set.pciArfcnPairs)
        assertTrue("1" in set.allowedTokens)
        assertTrue(set.hasCoordinateNear(10.1, 1))
        assertTrue(set.hasCoordinateNear(30.46, 2))
        assertFalse(set.hasCoordinateNear(20.5, 1), "a fix older than 7 days is not sensitive")
        assertEquals(2, set.coordinateCount)
    }

    @Test
    fun fixWithATimeAfterNowIsSensitive() = runTest {
        fixes.insertFixes(listOf(fix(now + DAY_MS, FIX_LAT, FIX_LON)))
        assertTrue(provider().refresh().hasCoordinateNear(10.12, 2))
    }

    @Test
    fun invalidCoordinatesAndNegativeNumbersAreIgnored() = runTest {
        cells.upsertCell(testCell(lastSeenMs = now, cid = -5, tacLac = null, pci = null, mcc = 5000))
        fixes.insertFixes(listOf(fix(now, Double.NaN, 200.0), fix(now, 95.0, Double.POSITIVE_INFINITY)))
        val set = provider().refresh()
        assertEquals(0, set.coordinateCount)
        assertTrue(set.pciArfcnPairs.isEmpty())
        assertTrue(set.allowedTokens.isEmpty())
        assertTrue(set.decimal.values.none { it == LeakKind.CellId || it == LeakKind.AreaCode })
    }

    @Test
    fun identifiersAreKeptInEveryForm() = runTest {
        val set = provider().refresh()
        assertEquals(LeakKind.Imsi, set.decimal["1010000000001"])
        assertEquals(LeakKind.Imei, set.decimal["123450000000017"])
        assertEquals(LeakKind.Imei, set.decimal["12345000000001"], "the IMEI without its check digit")
        assertEquals(LeakKind.Iccid, set.decimal["8900101000000000001"], "the ICCID without its filler")
        assertEquals(LeakKind.Msisdn, set.decimal["15550000001"])
        assertEquals(LeakKind.Msisdn, set.decimal["5550000001"], "the national number")
        assertNotNull(set.hex[java.math.BigInteger("8900101000000000001").toString(16)])
    }

    @Test
    fun identifierKindWinsOverACellKind() = runTest {
        cells.upsertCell(testCell(lastSeenMs = now, cid = 1_010_000_000_001L))
        assertEquals(LeakKind.Imsi, provider().refresh().decimal["1010000000001"])
    }

    @Test
    fun maskValuesHoldIdentifiersAndKeysLongestFirst() = runTest {
        cells.upsertCell(testCell(lastSeenMs = now))
        val p = provider()
        p.refresh()
        val mask = p.current().toList()
        assertTrue(CELL_KEY in mask)
        assertTrue("1010000000001" in mask)
        assertEquals(mask.sortedByDescending { it.length }, mask)
    }

    @Test
    fun snapshotIsNotUsedWhenItIsTooOld() = runTest {
        val p = provider()
        val set = p.refresh()
        mono += SensitiveValuesProvider.MAX_AGE_MS
        assertSame(set, p.snapshot())
        mono += 1
        assertNull(p.snapshot())
        assertFailsWith<IllegalStateException> { p.current() }
    }

    @Test
    fun snapshotFromAnotherClockIsNotUsed() = runTest {
        val p = provider()
        p.refresh()
        mono -= 1
        assertNull(p.snapshot(), "a snapshot from the future is not trusted")
    }

    @Test
    fun failedBuildKeepsTheCurrentSnapshot() = runTest {
        val p = provider()
        val set = p.refresh()
        ids.failWith = IOException("SIM not ready")
        assertFailsWith<IOException> { p.refresh() }
        assertSame(set, p.snapshot())
    }

    @Test
    fun limitsKeepTheNewestCellsAndFixesAndCountTheRest() = runTest {
        cells.upsertCell(
            testCell(lastSeenMs = now - 2 * DAY_MS, key = "lte:001-01:9:555555", cid = 555_555L, tacLac = 9),
        )
        cells.upsertCell(testCell(lastSeenMs = now - DAY_MS))
        fixes.insertFixes(listOf(fix(now - 2 * DAY_MS, 20.5, 40.5), fix(now - DAY_MS, FIX_LAT, FIX_LON)))
        val set = provider(maxCells = 1, maxFixes = 1).refresh()
        assertEquals(1, set.droppedCells)
        assertEquals(1, set.droppedFixes)
        assertEquals(LeakKind.CellId, set.decimal["123456"])
        assertNull(set.decimal["555555"])
        assertTrue(set.hasCoordinateNear(10.1, 1))
        assertFalse(set.hasCoordinateNear(20.5, 1))
    }

    @Test
    fun limitsMustBePositive() {
        assertFailsWith<IllegalArgumentException> { provider(maxCells = 0) }
        assertFailsWith<IllegalArgumentException> { provider(maxFixes = 0) }
    }

    @Test
    fun startBuildsAtOnceThenOnAChangeAndNeverOnATimer() = runTest {
        val p = provider()
        val changes = MutableSharedFlow<Unit>()
        p.start(backgroundScope, changes)
        runCurrent()
        assertEquals(1, ids.calls)
        assertNotNull(p.snapshot())

        // No change and no request: no build, however long it takes.
        advanceTimeBy(24L * 60 * 60 * 1000)
        runCurrent()
        assertEquals(1, ids.calls)

        // A change builds at once, with no wait.
        changes.emit(Unit)
        runCurrent()
        assertEquals(2, ids.calls)
        assertEquals(0L, testScheduler.currentTime - 24L * 60 * 60 * 1000)
    }

    @Test
    fun aRequestThatFindsAnOldSetStartsOneBuildAndKeepsTheOldSetUntilItExpires() = runTest {
        val p = provider()
        p.start(backgroundScope, MutableSharedFlow())
        runCurrent()
        val first = p.snapshot()
        assertNotNull(first)
        assertEquals(1, ids.calls)

        // Fresh enough: the request builds nothing.
        mono += SensitiveValuesProvider.REFRESH_MS
        assertSame(first, p.snapshot())
        runCurrent()
        assertEquals(1, ids.calls)

        // Older than the refresh age: the request still gets the old set and starts one build.
        mono += 1
        assertSame(first, p.snapshot())
        assertSame(first, p.snapshot())
        runCurrent()
        assertEquals(2, ids.calls)
        val second = p.snapshot()
        assertNotNull(second)
        assertFalse(first === second)
    }

    @Test
    fun aRequestThatFindsAnExpiredSetIsBlockedAndTheNextOneGetsANewSet() = runTest {
        val p = provider()
        p.start(backgroundScope, MutableSharedFlow())
        runCurrent()
        mono += SensitiveValuesProvider.MAX_AGE_MS + 1

        assertNull(p.snapshot())
        runCurrent()

        assertEquals(2, ids.calls)
        assertNotNull(p.snapshot())
    }

    @Test
    fun aFailedBuildWaitsForTheNextChangeAndHasNoRetryTimer() = runTest {
        val p = provider()
        val changes = MutableSharedFlow<Unit>()
        ids.failWith = IOException("SIM not ready")
        p.start(backgroundScope, changes)
        runCurrent()
        assertEquals(1, ids.calls)

        advanceTimeBy(24L * 60 * 60 * 1000)
        runCurrent()
        assertEquals(1, ids.calls)

        ids.failWith = null
        changes.emit(Unit)
        runCurrent()
        assertEquals(2, ids.calls)
        assertNotNull(p.snapshot())
    }
}
