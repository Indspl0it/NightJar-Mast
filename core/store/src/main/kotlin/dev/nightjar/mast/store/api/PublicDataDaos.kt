package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow

/** Own-history towers. External tower packs are withdrawn and have no functions here. */
interface TowerDao {
    /**
     * Inserts the tower, or replaces the row with the same (radio, mcc, mnc, area, cid, source)
     * and keeps its id. Returns the row id.
     */
    suspend fun upsertTower(row: TowerRow): Long

    /** The tower with this key, or null. */
    suspend fun find(
        radio: String,
        mcc: Int,
        mnc: Int,
        area: Long,
        cid: Long,
        source: String = TowerRow.SOURCE_OWN,
    ): TowerRow?

    /** Sets the trust JSON of a tower. Returns false when no such tower exists. */
    suspend fun updateTrust(id: Long, trust: String?): Boolean

    /** Towers with a position inside the box (edges included), ordered by id. */
    suspend fun inBox(south: Double, west: Double, north: Double, east: Double): List<TowerRow>

    fun observeInBox(south: Double, west: Double, north: Double, east: Double): Flow<List<TowerRow>>

    /**
     * Every own tower that the user marked as untrusted (the trust JSON holds `"user":"untrusted"`),
     * ordered by id. The flow emits again when a mark is set or removed.
     */
    fun observeUserUntrusted(): Flow<List<TowerRow>>
}

/** Installed downloaded artifacts and map tile boxes. */
interface DataPackDao {
    /** Inserts a pack. A pack with an existing (packKey, version) throws [IllegalArgumentException]. */
    suspend fun insertPack(row: DataPackRow): Long

    /** Sets the state of a pack. Returns false when no such pack exists. */
    suspend fun setPackState(id: Long, state: String, rejectReason: String? = null): Boolean

    /** The active pack of the key, or null. */
    suspend fun activePack(packKey: String): DataPackRow?

    /** Packs of the key, highest version first. */
    suspend fun packs(packKey: String): List<DataPackRow>

    /** Deletes every pack of the key. Returns the number of deleted rows. */
    suspend fun deletePacks(packKey: String): Int

    suspend fun insertBox(row: TileBoxRow): Long

    /** Replaces the box with the same id. Returns false when no such box exists. */
    suspend fun updateBox(row: TileBoxRow): Boolean

    suspend fun box(id: Long): TileBoxRow?

    /** Returns false when no such box exists. */
    suspend fun deleteBox(id: Long): Boolean

    /** All boxes, ordered by id. */
    fun observeBoxes(): Flow<List<TileBoxRow>>
}

/** The map region files on the phone and the ones that download. */
interface MapRegionDao {
    /** Every row, ordered by region id then build. Emits again on each change. */
    fun observeAll(): Flow<List<MapRegionRow>>

    /** Every row, ordered by region id then build. */
    suspend fun all(): List<MapRegionRow>

    suspend fun get(id: String, build: String): MapRegionRow?

    /** Inserts the row, or replaces the row with the same region id and build. */
    suspend fun upsert(row: MapRegionRow)

    /**
     * Inserts the row only when no row has its region id and build, in one step in the database.
     * Returns false and changes nothing when the row exists, so two callers that plan the same
     * build never reset the progress of the one that already downloads.
     */
    suspend fun insertIfAbsent(row: MapRegionRow): Boolean

    /** Saves the progress of a partial file. Returns false when no such row exists. */
    suspend fun updateProgress(id: String, build: String, doneBytes: Long, etag: String?): Boolean

    /** Sets the state of a row. Returns false when no such row exists. */
    suspend fun setState(id: String, build: String, state: String): Boolean

    /** Records that the map showed the complete file of the region at [atMs]. */
    suspend fun markUsed(id: String, atMs: Long)

    /**
     * Marks the row complete in one transaction and deletes every other build of the region.
     * Returns the deleted rows, so the caller can delete their files, or null when the row does not exist.
     */
    suspend fun promote(id: String, build: String, atMs: Long): List<MapRegionRow>?

    /** Deletes one build. Returns false when no such row exists. */
    suspend fun deleteBuild(id: String, build: String): Boolean

    /** Deletes every build of the region. Returns the deleted rows. */
    suspend fun delete(id: String): List<MapRegionRow>
}

/** The download audit log. */
interface DownloadLogDao {
    suspend fun insert(row: DownloadRow): Long

    suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow>

    /** The newest [limit] requests, newest first. */
    fun observeRecent(limit: Int): Flow<List<DownloadRow>>
}
