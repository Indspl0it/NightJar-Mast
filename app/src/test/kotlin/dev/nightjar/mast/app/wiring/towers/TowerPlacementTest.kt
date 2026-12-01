package dev.nightjar.mast.app.wiring.towers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readers.familiarDays
import dev.nightjar.mast.app.wiring.readers.towerTrust
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSighting
import java.time.ZoneOffset
import dev.nightjar.mast.app.wiring.recorder.MemoryTowerDao
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.ui.map.tower.TowerTrustJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test

class TowerPlacementTest {

    private val cell = "lte:001-01:4660:1234567"

    private fun fix(ts: Long, lat: Double, lon: Double, acc: Double? = 20.0) =
        LocationFixRow(id = ts, tsMs = ts, lat = lat, lon = lon, accM = acc, provider = "fused", moving = false)

    private fun sample(ts: Long, key: String?) =
        CellSampleRow(tsMs = ts, simId = 1, netType = "lte", cellKey = key, rsrp = -90.0, screenOn = true)

    @Test
    fun eachFixPairsWithTheServingSampleInForceAtItsTime() {
        val samples = listOf(sample(1_000, cell), sample(20_000, null), sample(40_000, cell))
        val fixes = listOf(
            fix(500, 0.0, 0.0),
            fix(3_000, 1.0, 1.0),
            fix(20_000, 2.0, 2.0),
            fix(30_000, 3.0, 3.0),
            fix(100_000, 4.0, 4.0),
        )

        val pairs = CellPositionMath.match(1, fixes, samples)

        // 500 ms is before the first sample; 3 s is held by the 1 s sample; 20 s and 30 s are held
        // by a sample without a key; 100 s is held by the 40 s sample, 60 s ago.
        assertThat(pairs.map { it.fix.tsMs }).containsExactly(3_000L, 100_000L).inOrder()
        assertThat(pairs.map { it.cellKey }.toSet()).containsExactly(cell)
    }

    @Test
    fun aFixMoreThanTwoMinutesAfterItsSampleIsNotPaired() {
        val pairs = CellPositionMath.match(1, listOf(fix(200_000, 1.0, 1.0)), listOf(sample(1_000, cell)))

        assertThat(pairs).isEmpty()
    }

    @Test
    fun mergeMovesTheCentroidAndKeepsTheRange() {
        val first = CellPositionMath.merge(null, listOf(fix(1, 10.0, 20.0), fix(2, 10.002, 20.0)), 500, 35_000.0)!!
        assertThat(first.lat).isWithin(1e-9).of(10.001)
        assertThat(first.weight).isEqualTo(2)
        assertThat(first.rangeM).isAtLeast(100.0)
        val second = CellPositionMath.merge(first, listOf(fix(3, 10.001, 20.0)), 500, 35_000.0)!!
        assertThat(second.weight).isEqualTo(3)
        assertThat(second.rangeM).isAtLeast(first.rangeM)
        assertThat(CellPositionMath.merge(first, emptyList(), 500, 35_000.0)).isEqualTo(first)
    }

    @Test
    fun theOldCentroidWeightIsCapped() {
        val old = CellPosition(0.0, 0.0, 10.0, weight = 10_000)
        val next = CellPositionMath.merge(old, listOf(fix(1, 1.0, 0.0)), maxOldWeight = 9, maxRangeM = 1e9)!!
        assertThat(next.lat).isWithin(1e-9).of(0.1)
        assertThat(next.weight).isEqualTo(10_001)
    }

    @Test
    fun trustRules() {
        assertThat(towerTrust(userTrusted = true, linked = true, seen = true, familiarDays = 0)).isEqualTo(TowerTrust.TRUSTED)
        assertThat(towerTrust(false, linked = true, seen = true, familiarDays = 5)).isEqualTo(TowerTrust.UNTRUSTED)
        assertThat(towerTrust(false, false, seen = false, familiarDays = 0)).isEqualTo(TowerTrust.UNKNOWN)
        assertThat(towerTrust(false, false, seen = true, familiarDays = 3)).isEqualTo(TowerTrust.TRUSTED)
        assertThat(towerTrust(false, false, seen = true, familiarDays = 2)).isEqualTo(TowerTrust.NEW)
    }

    @Test
    fun familiarDaysCountSeparateDaysAtOnePlace() {
        val zone = ZoneOffset.UTC
        val day = 86_400_000L
        fun seen(ts: Long, lat: Double?, lon: Double?) =
            CellSighting(tsMs = ts, sim = null, cellKey = cell, role = CellRole.SERVING, lat = lat, lon = lon)
        val home = listOf(seen(0, 12.0, 77.0), seen(1_000, 12.0, 77.0), seen(day, 12.0001, 77.0), seen(2 * day, 12.0, 77.0))
        assertThat(familiarDays(home, zone)).isEqualTo(3)
        // Three days, but at two places: neither place has three days.
        val split = listOf(seen(0, 12.0, 77.0), seen(day, 12.0, 77.0), seen(2 * day, 13.0, 78.0))
        assertThat(familiarDays(split, zone)).isEqualTo(2)
        assertThat(familiarDays(listOf(seen(0, null, null), seen(day, null, null), seen(2 * day, null, null)), zone)).isEqualTo(0)
    }

    @Test
    fun trustJsonKeepsOtherStages() {
        assertThat(TowerTrustJson.withUserTrusted(null)).isEqualTo("{\"user\":\"trusted\"}")
        assertThat(TowerTrustJson.withUserTrusted("not json")).isEqualTo("{\"user\":\"trusted\"}")
        assertThat(TowerTrustJson.withUserTrusted("{\"seen\":\"pass\"}")).isEqualTo("{\"user\":\"trusted\",\"seen\":\"pass\"}")
        assertThat(TowerTrustJson.withUserTrusted("{\"user\" : \"none\"}")).isEqualTo("{\"user\":\"trusted\"}")
        assertThat(TowerTrustJson.userTrusted("{\"user\":\"trusted\"}")).isTrue()
        assertThat(TowerTrustJson.userTrusted("{\"user\":\"none\"}")).isFalse()
        assertThat(TowerTrustJson.userTrusted(null)).isFalse()
    }

    @Test
    fun trustJsonRemovesOnlyTheUserStage() {
        assertThat(TowerTrustJson.withoutUserTrusted("{\"user\":\"trusted\"}")).isNull()
        assertThat(TowerTrustJson.withoutUserTrusted("{\"user\":\"trusted\",\"seen\":\"pass\"}")).isEqualTo("{\"seen\":\"pass\"}")
        assertThat(TowerTrustJson.withoutUserTrusted("{\"seen\":\"pass\", \"user\" : \"trusted\"}")).isEqualTo("{\"seen\":\"pass\"}")
        assertThat(TowerTrustJson.withoutUserTrusted("{\"note\":\"a,b\",\"user\":\"trusted\"}")).isEqualTo("{\"note\":\"a,b\"}")
        assertThat(TowerTrustJson.withoutUserTrusted("{\"seen\":\"pass\"}")).isEqualTo("{\"seen\":\"pass\"}")
        assertThat(TowerTrustJson.withoutUserTrusted(null)).isNull()
        assertThat(TowerTrustJson.withoutUserTrusted("not json")).isNull()
        val marked = TowerTrustJson.withUserTrusted("{\"seen\":\"pass\"}")
        assertThat(TowerTrustJson.withoutUserTrusted(marked)).isEqualTo("{\"seen\":\"pass\"}")
    }

    @Test
    fun markTrustedCreatesOrUpdatesTheOwnRow() = runTest {
        val dao = MemoryTowerDao()
        val trust = StoreTowerTrustOverrides(dao)
        trust.markTrusted(cell)
        val row = dao.towers.single()
        assertThat(row.source).isEqualTo(TowerRow.SOURCE_OWN)
        assertThat(row.radio).isEqualTo("lte")
        assertThat(row.cid).isEqualTo(1_234_567L)
        assertThat(TowerTrustJson.userTrusted(row.trust)).isTrue()
        trust.markTrusted(cell)
        assertThat(dao.towers).hasSize(1)
    }

    @Test
    fun clearTrustedTakesTheUserStageOffAgainAndKeepsTheRow() = runTest {
        val dao = MemoryTowerDao()
        val trust = StoreTowerTrustOverrides(dao)
        trust.markTrusted(cell)
        assertThat(TowerTrustJson.userTrusted(dao.towers.single().trust)).isTrue()
        trust.clearTrusted(cell)
        assertThat(dao.towers).hasSize(1)
        assertThat(TowerTrustJson.userTrusted(dao.towers.single().trust)).isFalse()
        // Nothing to undo: no row is made and nothing throws.
        val empty = MemoryTowerDao()
        StoreTowerTrustOverrides(empty).clearTrusted(cell)
        assertThat(empty.towers).isEmpty()
    }

    @Test
    fun aLocalCellCannotBeTrusted() = runTest {
        val dao = MemoryTowerDao()
        val local = "lte:local:300:112"
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { StoreTowerTrustOverrides(dao).markTrusted(local) }
        }
        assertThat(dao.towers).isEmpty()
    }

    @Test
    fun servingFixesAreNewestFirstAndOnlyServingWithPosition() {
        val rows = listOf(
            CellSightingRow(tsMs = 1, cellKey = cell, role = "serving", lat = 1.0, lon = 1.0, accM = 10.0),
            CellSightingRow(tsMs = 3, cellKey = cell, role = "serving", lat = 3.0, lon = 3.0),
            CellSightingRow(tsMs = 2, cellKey = cell, role = "neighbour", lat = 2.0, lon = 2.0),
            CellSightingRow(tsMs = 4, cellKey = cell, role = "serving"),
        )
        val fixes = SightingServingFixSource.fixesOf(rows, limit = 5)
        assertThat(fixes.map { it.latitudeDeg }).containsExactly(3.0, 1.0).inOrder()
        assertThat(fixes.last().accuracyM).isEqualTo(10.0)
    }

    @Test
    fun servingFixSourceGivesNothingOnTheMainThreadOrOnFailure() {
        val main = SightingServingFixSource({ _, _, _ -> error("no read") }, Dispatchers.Unconfined, { 0L }, { true })
        assertThat(main.fixesWhileServing(cell)).isEmpty()
        val failing = SightingServingFixSource({ _, _, _ -> error("broken") }, Dispatchers.Unconfined, { 0L }, { false })
        assertThat(failing.fixesWhileServing(cell)).isEmpty()
    }
}
