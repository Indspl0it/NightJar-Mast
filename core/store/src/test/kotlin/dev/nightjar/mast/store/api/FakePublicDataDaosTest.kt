package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class FakePublicDataDaosTest {
    private val store = FakeStore()

    private fun tower(cid: Long, lat: Double? = null, lon: Double? = null) =
        TowerRow(radio = "lte", mcc = 1, mnc = 1, area = 10, cid = cid, lat = lat, lon = lon)

    @Test
    fun towerUpsertKeepsOneRowPerKey() = runTest {
        val dao = store.towerDao
        val id = dao.upsertTower(tower(1))
        assertThat(dao.upsertTower(tower(1, lat = 0.5, lon = 0.5))).isEqualTo(id)
        assertThat(dao.find("lte", 1, 1, 10, 1)?.lat).isEqualTo(0.5)
        assertThat(dao.find("lte", 1, 1, 10, 2)).isNull()
        assertThat(dao.find("lte", 1, 1, 10, 1, source = "other")).isNull()
        assertThat(dao.updateTrust(id, "{}")).isTrue()
        assertThat(dao.find("lte", 1, 1, 10, 1)?.trust).isEqualTo("{}")
        assertThat(dao.updateTrust(99, null)).isFalse()
        assertFailsWith<IllegalArgumentException> { dao.upsertTower(tower(3).copy(packId = 1)) }
    }

    @Test
    fun towersInBoxIncludeTheEdges() = runTest {
        val dao = store.towerDao
        dao.upsertTower(tower(1, lat = 1.0, lon = 1.0))
        dao.upsertTower(tower(2, lat = 2.0, lon = 2.0))
        dao.upsertTower(tower(3))
        assertThat(dao.inBox(south = 0.0, west = 0.0, north = 1.0, east = 1.0).map { it.cid }).containsExactly(1L)
        dao.observeInBox(south = 0.0, west = 0.0, north = 2.0, east = 2.0).test {
            assertThat(awaitItem().map { it.cid }).containsExactly(1L, 2L).inOrder()
            dao.upsertTower(tower(3, lat = 1.5, lon = 1.5))
            assertThat(awaitItem()).hasSize(3)
        }
    }

    @Test
    fun dataPacksAreUniquePerKeyAndVersion() = runTest {
        val dao = store.dataPackDao
        val pack = DataPackRow(
            kind = "tower_pack",
            packKey = "region",
            version = 1,
            sha256 = "00",
            sizeBytes = 1,
            path = "packs/region-1",
            state = "active",
            installedMs = 0,
        )
        dao.insertPack(pack)
        val second = dao.insertPack(pack.copy(version = 2, state = "staged"))
        assertFailsWith<IllegalArgumentException> { dao.insertPack(pack) }
        assertThat(dao.activePack("region")?.version).isEqualTo(1)
        assertThat(dao.setPackState(second, "active")).isTrue()
        assertThat(dao.activePack("region")?.version).isEqualTo(2)
        assertThat(dao.setPackState(99, "active")).isFalse()
        assertThat(dao.packs("region").map { it.version }).containsExactly(2, 1).inOrder()
        assertThat(dao.deletePacks("region")).isEqualTo(2)
        assertThat(dao.activePack("region")).isNull()
    }

    @Test
    fun tileBoxesAndDownloadLog() = runTest {
        val dao = store.dataPackDao
        val box = TileBoxRow(
            west = 0.0,
            south = 0.0,
            east = 1.0,
            north = 1.0,
            zmin = 1,
            zmax = 14,
            kind = "city",
            tileCount = 10,
            state = "downloading",
            createdMs = 0,
        )
        val id = dao.insertBox(box)
        assertThat(dao.updateBox(checkNotNull(dao.box(id)).copy(doneCount = 10))).isTrue()
        assertThat(dao.box(id)?.doneCount).isEqualTo(10)
        assertThat(dao.updateBox(box.copy(id = 99))).isFalse()
        dao.observeBoxes().test {
            assertThat(awaitItem()).hasSize(1)
            assertThat(dao.deleteBox(id)).isTrue()
            assertThat(awaitItem()).isEmpty()
        }
        val log = store.downloadLogDao
        val request = DownloadRow(tsMs = 5, jobId = "job-1", purpose = "tiles", host = "example.org", path = "/1", bytesIn = 10)
        log.insert(request)
        log.insert(request.copy(tsMs = 15))
        assertThat(log.between(0, 10)).hasSize(1)
        log.observeRecent(1).test {
            assertThat(awaitItem().single().tsMs).isEqualTo(15)
        }
    }
}
