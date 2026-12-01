package dev.nightjar.mast.store.events

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import dev.nightjar.mast.store.api.PinDao
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.PinnedEventRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [PinDao] for `pins` and `pinned_events`.
 *
 * The abstract members are the SQL. Consumers use the [PinDao] functions only.
 */
@Dao
abstract class RoomPinDao : PinDao {

    // ----- pins -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertPinEntity(entity: PinEntity): Long

    @Query("DELETE FROM pins WHERE id = :id")
    abstract suspend fun deletePinById(id: Long): Int

    @Query("SELECT * FROM pins WHERE from_ms < :toMs AND to_ms >= :fromMs ORDER BY from_ms, id")
    abstract suspend fun pinEntitiesOverlapping(fromMs: Long, toMs: Long): List<PinEntity>

    @Query("SELECT * FROM pins WHERE incident_id = :incidentId ORDER BY from_ms, id")
    abstract suspend fun pinEntitiesForIncident(incidentId: Long): List<PinEntity>

    @Query("SELECT * FROM pins ORDER BY from_ms, id")
    abstract fun observePinEntities(): Flow<List<PinEntity>>

    override suspend fun insertPin(row: PinRow): Long = insertPinEntity(row.toEntity())

    override suspend fun deletePin(id: Long): Boolean = deletePinById(id) > 0

    override suspend fun pinsOverlapping(fromMs: Long, toMs: Long): List<PinRow> =
        pinEntitiesOverlapping(fromMs, toMs).map { it.toRow() }

    override suspend fun pinsForIncident(incidentId: Long): List<PinRow> =
        pinEntitiesForIncident(incidentId).map { it.toRow() }

    override fun observePins(): Flow<List<PinRow>> = observePinEntities().map { list -> list.map { it.toRow() } }

    // ----- pinned_events -----

    /**
     * Existing pairs are ignored. A missing incident or event still fails: SQLite never applies
     * the conflict clause to foreign-key constraints.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertPinnedEventEntities(entities: List<PinnedEventEntity>)

    @Query("SELECT event_id FROM pinned_events WHERE incident_id = :incidentId ORDER BY event_id")
    abstract suspend fun pinnedEventIdList(incidentId: Long): List<Long>

    @Query("SELECT EXISTS(SELECT 1 FROM pinned_events WHERE event_id = :eventId)")
    abstract suspend fun pinnedEventExists(eventId: Long): Boolean

    override suspend fun insertPinnedEvents(rows: List<PinnedEventRow>) {
        if (rows.isNotEmpty()) insertPinnedEventEntities(rows.map { it.toEntity() })
    }

    override suspend fun pinnedEventIds(incidentId: Long): List<Long> = pinnedEventIdList(incidentId)

    override suspend fun isEventPinned(eventId: Long): Boolean = pinnedEventExists(eventId)
}
