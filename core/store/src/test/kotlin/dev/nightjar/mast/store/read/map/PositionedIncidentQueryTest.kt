package dev.nightjar.mast.store.read.map

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class PositionedIncidentQueryTest {

    private val store = FakeStore()
    private val query = PositionedIncidentQuery(store.incidentDao, store.locationDao, store.cellDao)
    private val span = TimeSpan(0, 10 * HOUR)

    private suspend fun incident(openedMs: Long, verdict: Int = 1, cellKey: String? = null): Long =
        store.incidentDao.insertIncident(
            IncidentRow(
                kind = "forced_2g",
                verdict = verdict,
                verdictMax = verdict,
                verdictPreGate = verdict,
                state = "closed",
                signatureHash = "sig-$openedMs-$verdict",
                primaryCellKey = cellKey,
                openedMs = openedMs,
                lastMs = openedMs + MINUTE,
                closedMs = openedMs + MINUTE,
                ruleVersion = "1",
            ),
        )

    private suspend fun fix(tsMs: Long, lat: Double, lon: Double, accM: Double? = 8.0) {
        store.locationDao.insertFixes(listOf(LocationFixRow(tsMs = tsMs, lat = lat, lon = lon, accM = accM, provider = "gps", moving = false)))
    }

    private suspend fun cell(cid: Long, lat: Double?, lon: Double?, accM: Double? = 120.4): String {
        val key = CellKeys.global("lte", "001", "01", 1, cid)
        store.cellDao.upsertCell(
            CellRow(cellKey = key, netType = "lte", firstSeenMs = 0, lastSeenMs = HOUR, approxLat = lat, approxLon = lon, approxAccM = accM),
        )
        return key
    }

    @Test
    fun anIncidentTakesTheNearestFixInTheWindow() = runTest {
        val id = incident(5 * HOUR)
        fix(5 * HOUR - 8 * MINUTE, 1.0, 1.0)
        fix(5 * HOUR + 2 * MINUTE, 52.5, 13.4, accM = 7.2)
        val result = query.incidents(span)
        val pin = result.incidents.single()
        assertEquals(id, pin.incidentId)
        assertEquals(52.5, pin.position.lat)
        assertEquals(13.4, pin.position.lon)
        assertEquals(8, pin.accuracyM)
        assertEquals(IncidentPositionSource.PHONE_FIX, pin.source)
        assertEquals(Verdict.WORTH_A_LOOK, pin.verdict)
    }

    @Test
    fun withNoCloseFixTheIncidentTakesTheSavedPositionOfItsCell() = runTest {
        val key = cell(1, 48.1, 11.5)
        incident(5 * HOUR, cellKey = key)
        fix(5 * HOUR + 11 * MINUTE, 52.5, 13.4)
        val pin = query.incidents(span).incidents.single()
        assertEquals(48.1, pin.position.lat)
        assertEquals(11.5, pin.position.lon)
        assertEquals(121, pin.accuracyM)
        assertEquals(IncidentPositionSource.CELL, pin.source)
    }

    @Test
    fun aFixWithAPoorAccuracyDoesNotPlaceAnIncident() = runTest {
        val key = cell(1, 48.1, 11.5)
        incident(5 * HOUR, cellKey = key)
        fix(5 * HOUR, 52.5, 13.4, accM = 800.0)
        assertEquals(IncidentPositionSource.CELL, query.incidents(span).incidents.single().source)
    }

    @Test
    fun anIncidentWithNoFixAndNoCellPositionIsCountedAsWithoutPosition() = runTest {
        val noPosition = cell(1, null, null)
        incident(2 * HOUR, cellKey = noPosition)
        incident(3 * HOUR)
        val result = query.incidents(span)
        assertEquals(emptyList(), result.incidents)
        assertEquals(2, result.withoutPosition)
        assertEquals(0, result.dropped)
    }

    @Test
    fun onlyIncidentsThatStartedInTheSpanCountAndTheNewestComeFirst() = runTest {
        incident(HOUR)
        incident(3 * HOUR)
        incident(12 * HOUR)
        fix(HOUR, 1.0, 1.0)
        fix(3 * HOUR, 2.0, 2.0)
        fix(12 * HOUR, 3.0, 3.0)
        val result = query.incidents(span)
        assertEquals(listOf(3 * HOUR, HOUR), result.incidents.map { it.openedMs })
    }

    @Test
    fun anUnknownVerdictCodeIsInfo() = runTest {
        incident(HOUR, verdict = 9)
        fix(HOUR, 1.0, 1.0)
        assertEquals(Verdict.INFO, query.incidents(span).incidents.single().verdict)
    }

    @Test
    fun moreIncidentsThanTheLimitKeepTheNewestAndCountTheRest() = runTest {
        for (i in 0 until ReadLimits.MAX_ITEMS + 3) incident(i * MINUTE + 1)
        val result = query.incidents(span)
        assertEquals(3, result.dropped)
        assertEquals(ReadLimits.MAX_ITEMS, result.incidents.size + result.withoutPosition)
    }

    @Test
    fun closeIncidentsShareOneFixReadAndTheFallbackCellsComeInOneBatch() = runTest {
        val key = cell(1, 48.1, 11.5)
        // Three incidents inside one window, and one far away with no fix.
        incident(2 * HOUR)
        incident(2 * HOUR + MINUTE)
        incident(2 * HOUR + 3 * MINUTE)
        incident(8 * HOUR, cellKey = key)
        fix(2 * HOUR + MINUTE + 10_000L, 52.5, 13.4)
        val locations = store.locationDao
        val cellDao = store.cellDao
        var fixReads = 0
        var cellBatches = 0
        var singleCellReads = 0
        val countingLocations = object : LocationDao by locations {
            override suspend fun fixes(fromMs: Long, toMs: Long): List<LocationFixRow> {
                fixReads++
                return locations.fixes(fromMs, toMs)
            }
        }
        val countingCells = object : CellDao by cellDao {
            override suspend fun cellsByKeys(cellKeys: Collection<String>): Map<String, CellRow> {
                cellBatches++
                return cellDao.cellsByKeys(cellKeys)
            }

            override suspend fun cell(cellKey: String): CellRow? {
                singleCellReads++
                return cellDao.cell(cellKey)
            }
        }

        val result = PositionedIncidentQuery(store.incidentDao, countingLocations, countingCells).incidents(span)

        assertEquals(listOf(8 * HOUR, 2 * HOUR + 3 * MINUTE, 2 * HOUR + MINUTE, 2 * HOUR), result.incidents.map { it.openedMs })
        assertEquals(
            listOf(IncidentPositionSource.CELL, IncidentPositionSource.PHONE_FIX, IncidentPositionSource.PHONE_FIX, IncidentPositionSource.PHONE_FIX),
            result.incidents.map { it.source },
        )
        assertEquals(2, fixReads)
        assertEquals(1, cellBatches)
        assertEquals(0, singleCellReads)
    }

    @Test
    fun theNearerFixWinsAndATieTakesTheEarlierOne() = runTest {
        incident(5 * HOUR)
        fix(5 * HOUR - 4 * MINUTE, 1.0, 1.0)
        fix(5 * HOUR + 3 * MINUTE, 2.0, 2.0)
        assertEquals(2.0, query.incidents(span).incidents.single().position.lat)

        val tied = FakeStore()
        val tiedQuery = PositionedIncidentQuery(tied.incidentDao, tied.locationDao, tied.cellDao)
        tied.incidentDao.insertIncident(
            IncidentRow(
                kind = "forced_2g", verdict = 1, verdictMax = 1, verdictPreGate = 1, state = "closed",
                signatureHash = "tie", primaryCellKey = null, openedMs = 5 * HOUR, lastMs = 5 * HOUR,
                closedMs = 5 * HOUR, ruleVersion = "1",
            ),
        )
        tied.locationDao.insertFixes(
            listOf(
                LocationFixRow(tsMs = 5 * HOUR - 2 * MINUTE, lat = 1.0, lon = 1.0, accM = 5.0, provider = "gps", moving = false),
                LocationFixRow(tsMs = 5 * HOUR + 2 * MINUTE, lat = 2.0, lon = 2.0, accM = 5.0, provider = "gps", moving = false),
            ),
        )
        assertEquals(1.0, tiedQuery.incidents(span).incidents.single().position.lat)
    }

    @Test
    fun aSpanWithNoIncidentGivesNothing() = runTest {
        val result = query.incidents(span)
        assertEquals(0, result.incidents.size)
        assertEquals(0, result.withoutPosition)
        assertNull(result.incidents.firstOrNull())
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
