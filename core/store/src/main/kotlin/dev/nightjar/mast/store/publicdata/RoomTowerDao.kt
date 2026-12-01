package dev.nightjar.mast.store.publicdata

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [TowerDao] for `towers`.
 *
 * The abstract members are the SQL. Consumers use the [TowerDao] functions only.
 */
@Dao
abstract class RoomTowerDao : TowerDao {

    @Query(
        "SELECT id FROM towers WHERE radio = :radio AND mcc = :mcc AND mnc = :mnc AND area = :area " +
            "AND cid = :cid AND source = :source",
    )
    abstract suspend fun towerIdByKey(radio: String, mcc: Int, mnc: Int, area: Long, cid: Long, source: String): Long?

    @Query(
        "SELECT * FROM towers WHERE radio = :radio AND mcc = :mcc AND mnc = :mnc AND area = :area " +
            "AND cid = :cid AND source = :source",
    )
    abstract suspend fun towerEntityByKey(
        radio: String,
        mcc: Int,
        mnc: Int,
        area: Long,
        cid: Long,
        source: String,
    ): TowerEntity?

    /**
     * Inserts the row. A row with the same key is ignored and the result is -1. A pack id without a
     * tower pack fails the foreign key and throws.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertTowerEntityIgnore(entity: TowerEntity): Long

    /** Bulk insert for fixtures and imports. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertTowerEntities(entities: List<TowerEntity>): List<Long>

    /** Replaces every non-key column of the row with this key. Returns the number of rows changed. */
    @Query(
        "UPDATE towers SET pack_id = :packId, lat = :lat, lon = :lon, range_m = :rangeM, samples = :samples, " +
            "src_created_ms = :srcCreatedMs, src_updated_ms = :srcUpdatedMs, first_seen_ms = :firstSeenMs, " +
            "last_seen_ms = :lastSeenMs, trust = :trust " +
            "WHERE radio = :radio AND mcc = :mcc AND mnc = :mnc AND area = :area AND cid = :cid " +
            "AND source = :source",
    )
    abstract suspend fun updateTowerByKey(
        radio: String,
        mcc: Int,
        mnc: Int,
        area: Long,
        cid: Long,
        source: String,
        packId: Long?,
        lat: Double?,
        lon: Double?,
        rangeM: Int?,
        samples: Int?,
        srcCreatedMs: Long?,
        srcUpdatedMs: Long?,
        firstSeenMs: Long?,
        lastSeenMs: Long?,
        trust: String?,
    ): Int

    @Query("UPDATE towers SET trust = :trust WHERE id = :id")
    abstract suspend fun updateTrustById(id: Long, trust: String?): Int

    @Query(
        "SELECT * FROM towers WHERE lat BETWEEN :south AND :north AND lon BETWEEN :west AND :east ORDER BY id",
    )
    abstract suspend fun towerEntitiesInBox(south: Double, west: Double, north: Double, east: Double): List<TowerEntity>

    @Query(
        "SELECT * FROM towers WHERE lat BETWEEN :south AND :north AND lon BETWEEN :west AND :east ORDER BY id",
    )
    abstract fun observeTowerEntitiesInBox(
        south: Double,
        west: Double,
        north: Double,
        east: Double,
    ): Flow<List<TowerEntity>>

    @Query("SELECT * FROM towers WHERE source = 'own' AND trust LIKE '%\"user\":\"untrusted\"%' ORDER BY id")
    abstract fun observeUserUntrustedEntities(): Flow<List<TowerEntity>>

    /** Insert, ignoring a row with the same key, then update that key. The id of an existing row stays. */
    @Transaction
    override suspend fun upsertTower(row: TowerRow): Long {
        val inserted = insertTowerEntityIgnore(row.toEntity().copy(id = 0))
        if (inserted != -1L) return inserted
        updateTowerByKey(
            radio = row.radio, mcc = row.mcc, mnc = row.mnc, area = row.area, cid = row.cid, source = row.source,
            packId = row.packId, lat = row.lat, lon = row.lon, rangeM = row.rangeM, samples = row.samples,
            srcCreatedMs = row.srcCreatedMs, srcUpdatedMs = row.srcUpdatedMs, firstSeenMs = row.firstSeenMs,
            lastSeenMs = row.lastSeenMs, trust = row.trust,
        )
        return checkNotNull(towerIdByKey(row.radio, row.mcc, row.mnc, row.area, row.cid, row.source)) {
            "towers row vanished during upsert"
        }
    }

    override suspend fun find(radio: String, mcc: Int, mnc: Int, area: Long, cid: Long, source: String): TowerRow? =
        towerEntityByKey(radio, mcc, mnc, area, cid, source)?.toRow()

    override suspend fun updateTrust(id: Long, trust: String?): Boolean = updateTrustById(id, trust) > 0

    override suspend fun inBox(south: Double, west: Double, north: Double, east: Double): List<TowerRow> =
        towerEntitiesInBox(south, west, north, east).map { it.toRow() }

    override fun observeInBox(south: Double, west: Double, north: Double, east: Double): Flow<List<TowerRow>> =
        observeTowerEntitiesInBox(south, west, north, east).map { list -> list.map { it.toRow() } }

    override fun observeUserUntrusted(): Flow<List<TowerRow>> =
        observeUserUntrustedEntities().map { list -> list.map { it.toRow() } }
}
