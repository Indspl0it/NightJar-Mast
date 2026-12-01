package dev.nightjar.mast.store.events

import dev.nightjar.mast.dal.api.plugin.SimSlot
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val byTime = compareBy<EventRow>({ it.tsMs }, { it.id })

/**
 * Room implementation of [EventDao] for `events`, `sims` and `schema_meta`.
 *
 * The abstract members are the SQL. Consumers use the [EventDao] functions only.
 */
@Dao
abstract class RoomEventDao : EventDao {

    // ----- sims -----

    /** Returns -1 when a row with the same ICCID hash exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertSimEntityIgnore(entity: SimEntity): Long

    @Update
    abstract suspend fun updateSimEntity(entity: SimEntity): Int

    @Query("SELECT * FROM sims WHERE id = :id")
    abstract suspend fun simEntity(id: Long): SimEntity?

    @Query("SELECT * FROM sims WHERE iccid_hash = :iccidHash")
    abstract suspend fun simEntityByIccidHash(iccidHash: String): SimEntity?

    @Query("SELECT * FROM sims ORDER BY id")
    abstract fun observeSimEntities(): Flow<List<SimEntity>>

    @Query("SELECT id FROM sims WHERE iccid_hash = :iccidHash")
    abstract suspend fun simIdByIccidHash(iccidHash: String): Long?

    /**
     * The row is keyed on the unique ICCID hash, not on the id. A plain upsert on id 0 never
     * updates, so this inserts with conflicts ignored, then updates the row with the same hash.
     */
    @Transaction
    override suspend fun upsertSim(sim: SimRow): Long {
        // Id 0 lets the database assign the id, so a caller id from another SIM cannot hit a key conflict.
        val entity = sim.toEntity().copy(id = 0)
        val inserted = insertSimEntityIgnore(entity)
        if (inserted != -1L) return inserted
        val id = checkNotNull(simIdByIccidHash(sim.iccidHash)) { "sims insert ignored, but no row has this ICCID hash" }
        updateSimEntity(entity.copy(id = id))
        return id
    }

    @Query("UPDATE sims SET iccid_hash = :newHash WHERE id = :id AND NOT EXISTS (SELECT 1 FROM sims WHERE iccid_hash = :newHash)")
    abstract suspend fun rekeySimEntity(id: Long, newHash: String): Int

    override suspend fun rekeySim(id: Long, newHash: String): Boolean = rekeySimEntity(id, newHash) > 0

    @Query("SELECT slot FROM sims WHERE id = :id")
    abstract suspend fun slotOfSim(id: Long): Int?

    @Query(
        "SELECT id FROM sims WHERE slot = :slot AND first_seen_ms <= :atMs " +
            "ORDER BY first_seen_ms DESC, id DESC LIMIT 1",
    )
    abstract suspend fun simIdBySlot(slot: Int, atMs: Long): Long?

    override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? =
        if (slot.isDevice) null else simIdBySlot(slot.index, atMs)

    override suspend fun slotForSimId(id: Long): SimSlot? =
        slotOfSim(id)?.takeIf { it >= 0 }?.let { SimSlot(it) }

    override suspend fun sim(id: Long): SimRow? = simEntity(id)?.toRow()

    override suspend fun simByIccidHash(iccidHash: String): SimRow? = simEntityByIccidHash(iccidHash)?.toRow()

    override fun observeSims(): Flow<List<SimRow>> = observeSimEntities().map { list -> list.map { it.toRow() } }

    // ----- schema_meta -----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertMetaEntity(entity: SchemaMetaEntity)

    @Query("SELECT value FROM schema_meta WHERE `key` = :key")
    abstract suspend fun metaValue(key: String): String?

    override suspend fun putMeta(key: String, value: String) = insertMetaEntity(SchemaMetaEntity(key, value))

    override suspend fun meta(key: String): String? = metaValue(key)

    // ----- events -----

    /** Returns -1 at the position of each row whose (boot_id, source, seq) exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertEventEntities(entities: List<EventEntity>): List<Long>

    @Query("SELECT * FROM events WHERE id = :id")
    abstract suspend fun eventEntity(id: Long): EventEntity?

    @Query("SELECT * FROM events WHERE id IN (:ids)")
    abstract suspend fun eventEntitiesByIds(ids: List<Long>): List<EventEntity>

    @Query(
        """
        SELECT * FROM events
        WHERE ts_ms >= :fromMs AND ts_ms < :toMs
          AND (:simId IS NULL OR sim_id = :simId)
          AND (:allTypes OR type IN (:types))
        ORDER BY ts_ms, id
        LIMIT :limit
        """,
    )
    abstract suspend fun eventEntitiesBetween(
        fromMs: Long,
        toMs: Long,
        simId: Long?,
        allTypes: Boolean,
        types: List<Int>,
        limit: Int,
    ): List<EventEntity>

    @Query(
        """
        SELECT * FROM events
        WHERE cell_key = :cellKey AND ts_ms >= :fromMs AND ts_ms < :toMs
        ORDER BY ts_ms, id
        """,
    )
    abstract suspend fun eventEntitiesForCell(cellKey: String, fromMs: Long, toMs: Long): List<EventEntity>

    @Query("SELECT MAX(seq) FROM events WHERE boot_id = :bootId AND source = :source")
    abstract suspend fun maxSeq(bootId: String, source: Int): Long?

    @Query("SELECT * FROM events ORDER BY ts_ms DESC, id DESC LIMIT :limit")
    abstract fun observeLatestEntities(limit: Int): Flow<List<EventEntity>>

    override suspend fun insertEvents(rows: List<EventRow>): List<Long> =
        if (rows.isEmpty()) emptyList() else insertEventEntities(rows.map { it.toEntity() })

    override suspend fun event(id: Long): EventRow? = eventEntity(id)?.toRow()

    @Transaction
    override suspend fun eventsByIds(ids: Collection<Long>): List<EventRow> =
        ids.distinct()
            .chunked(MAX_IN_LIST)
            .flatMap { chunk -> eventEntitiesByIds(chunk) }
            .map { it.toRow() }
            .sortedWith(byTime)

    override suspend fun eventsBetween(
        fromMs: Long,
        toMs: Long,
        simId: Long?,
        types: Set<Int>?,
        limit: Int,
    ): List<EventRow> =
        eventEntitiesBetween(
            fromMs = fromMs,
            toMs = toMs,
            simId = simId,
            allTypes = types == null,
            types = types?.toList() ?: emptyList(),
            limit = limit,
        ).map { it.toRow() }

    override suspend fun eventsForCell(cellKey: String, fromMs: Long, toMs: Long): List<EventRow> =
        eventEntitiesForCell(cellKey, fromMs, toMs).map { it.toRow() }

    override suspend fun lastSeq(bootId: String, source: Int): Long? = maxSeq(bootId, source)

    override fun observeLatest(limit: Int): Flow<List<EventRow>> =
        observeLatestEntities(limit).map { list -> list.map { it.toRow() } }
}
