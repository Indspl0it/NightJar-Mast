package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.MapRegionDao
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.flow.Flow

private data class TowerKey(val radio: String, val mcc: Int, val mnc: Int, val area: Long, val cid: Long, val source: String)

private fun TowerRow.key() = TowerKey(radio, mcc, mnc, area, cid, source)

/** The tower with this key. Shared with the cell history read model. */
internal fun Tables.findTower(radio: String, mcc: Int, mnc: Int, area: Long, cid: Long, source: String): TowerRow? {
    val key = TowerKey(radio, mcc, mnc, area, cid, source)
    return towers.values().firstOrNull { it.key() == key }
}

private fun Tables.towersInBox(south: Double, west: Double, north: Double, east: Double): List<TowerRow> =
    towers.values().filter {
        val lat = it.lat
        val lon = it.lon
        lat != null && lon != null && lat in south..north && lon in west..east
    }

/** In-memory [TowerDao]. */
class FakeTowerDao(private val db: FakeDatabase = FakeDatabase()) : TowerDao {
    override suspend fun upsertTower(row: TowerRow): Long = db.write {
        constraint(row.packId == null) { "towers.pack_id ${row.packId} has no tower pack" }
        val existing = findTower(row.radio, row.mcc, row.mnc, row.area, row.cid, row.source)
        if (existing != null) {
            towers.replace(row.copy(id = existing.id))
            existing.id
        } else {
            towers.insert(row)
        }
    }

    override suspend fun find(radio: String, mcc: Int, mnc: Int, area: Long, cid: Long, source: String): TowerRow? =
        db.read { findTower(radio, mcc, mnc, area, cid, source) }

    override suspend fun updateTrust(id: Long, trust: String?): Boolean =
        db.write { towers.update(id) { it.copy(trust = trust) } }

    override suspend fun inBox(south: Double, west: Double, north: Double, east: Double): List<TowerRow> =
        db.read { towersInBox(south, west, north, east) }

    override fun observeInBox(south: Double, west: Double, north: Double, east: Double): Flow<List<TowerRow>> =
        db.observe { towersInBox(south, west, north, east) }

    override fun observeUserUntrusted(): Flow<List<TowerRow>> =
        db.observe { towers.values().filter { it.source == TowerRow.SOURCE_OWN && it.trust?.contains(UNTRUSTED_MARK) == true } }

    private companion object {
        const val UNTRUSTED_MARK = "\"user\":\"untrusted\""
    }
}

/** In-memory [DataPackDao]. */
class FakeDataPackDao(private val db: FakeDatabase = FakeDatabase()) : DataPackDao {
    override suspend fun insertPack(row: DataPackRow): Long = db.write {
        constraint(dataPacks.values().none { it.packKey == row.packKey && it.version == row.version }) {
            "data_packs (${row.packKey}, ${row.version}) exists"
        }
        dataPacks.insert(row)
    }

    override suspend fun setPackState(id: Long, state: String, rejectReason: String?): Boolean =
        db.write { dataPacks.update(id) { it.copy(state = state, rejectReason = rejectReason) } }

    override suspend fun activePack(packKey: String): DataPackRow? =
        db.read { dataPacks.values().filter { it.packKey == packKey && it.state == "active" }.maxByOrNull { it.version } }

    override suspend fun packs(packKey: String): List<DataPackRow> =
        db.read { dataPacks.values().filter { it.packKey == packKey }.sortedByDescending { it.version } }

    override suspend fun deletePacks(packKey: String): Int = db.write { dataPacks.deleteWhere { it.packKey == packKey }.size }

    override suspend fun insertBox(row: TileBoxRow): Long = db.write { tileBoxes.insert(row) }

    override suspend fun updateBox(row: TileBoxRow): Boolean = db.write { tileBoxes.replace(row) }

    override suspend fun box(id: Long): TileBoxRow? = db.read { tileBoxes[id] }

    override suspend fun deleteBox(id: Long): Boolean = db.write { tileBoxes.delete(id) }

    override fun observeBoxes(): Flow<List<TileBoxRow>> = db.observe { tileBoxes.values() }
}

/** In-memory [MapRegionDao]. */
class FakeMapRegionDao(private val db: FakeDatabase = FakeDatabase()) : MapRegionDao {
    private val order = compareBy<MapRegionRow>({ it.id }, { it.build })

    override fun observeAll(): Flow<List<MapRegionRow>> = db.observe { mapRegions.values().sortedWith(order) }

    override suspend fun all(): List<MapRegionRow> = db.read { mapRegions.values().sortedWith(order) }

    override suspend fun get(id: String, build: String): MapRegionRow? = db.read { mapRegions[id to build] }

    override suspend fun upsert(row: MapRegionRow) = db.write { mapRegions.put(row) }

    override suspend fun insertIfAbsent(row: MapRegionRow): Boolean = db.write {
        if (mapRegions[row.id to row.build] != null) {
            false
        } else {
            mapRegions.put(row)
            true
        }
    }

    override suspend fun updateProgress(id: String, build: String, doneBytes: Long, etag: String?): Boolean = db.write {
        val row = mapRegions[id to build] ?: return@write false
        mapRegions.put(row.copy(doneBytes = doneBytes, etag = etag))
        true
    }

    override suspend fun setState(id: String, build: String, state: String): Boolean = db.write {
        val row = mapRegions[id to build] ?: return@write false
        mapRegions.put(row.copy(state = state))
        true
    }

    override suspend fun markUsed(id: String, atMs: Long) = db.write {
        mapRegions.values()
            .filter { it.id == id && it.state == MapRegionRow.STATE_COMPLETE }
            .forEach { mapRegions.put(it.copy(lastUsedMs = atMs)) }
    }

    override suspend fun promote(id: String, build: String, atMs: Long): List<MapRegionRow>? = db.write {
        val row = mapRegions[id to build] ?: return@write null
        val older = mapRegions.values().filter { it.id == id && it.build != build }
        older.forEach { mapRegions.delete(it.id to it.build) }
        mapRegions.put(
            row.copy(state = MapRegionRow.STATE_COMPLETE, doneBytes = row.bytes, etag = null, lastUsedMs = atMs),
        )
        older
    }

    override suspend fun deleteBuild(id: String, build: String): Boolean = db.write { mapRegions.delete(id to build) }

    override suspend fun delete(id: String): List<MapRegionRow> = db.write {
        val rows = mapRegions.values().filter { it.id == id }
        rows.forEach { mapRegions.delete(it.id to it.build) }
        rows
    }
}

/** In-memory [DownloadLogDao]. */
class FakeDownloadLogDao(private val db: FakeDatabase = FakeDatabase()) : DownloadLogDao {
    private val byTime = compareBy<DownloadRow>({ it.tsMs }, { it.id })

    override suspend fun insert(row: DownloadRow): Long = db.write { downloads.insert(row) }

    override suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow> =
        db.read { downloads.values().filter { inRange(it.tsMs, fromMs, toMs) }.sortedWith(byTime) }

    override fun observeRecent(limit: Int): Flow<List<DownloadRow>> =
        db.observe { downloads.values().sortedWith(byTime.reversed()).take(limit) }
}
