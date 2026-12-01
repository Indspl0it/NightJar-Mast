package dev.nightjar.mast.store.incidents

import androidx.room.Dao
import androidx.room.Query
import dev.nightjar.mast.store.api.IncidentRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The incident lane of the timeline read model.
 *
 * The timeline combines these rows with the network-type spans, the monitoring gaps and the modem restarts
 * of the same range. An incident is in the range when its span from `opened_ms` to `last_ms` overlaps
 * the half-open range from `fromMs` to `toMs`. Rows come ordered by `opened_ms`, then by id.
 */
@Dao
abstract class IncidentTimelineDao {

    @Query(
        """
        SELECT * FROM incidents
        WHERE opened_ms < :toMs AND last_ms >= :fromMs
        ORDER BY opened_ms, id
        """,
    )
    abstract suspend fun entitiesOverlapping(fromMs: Long, toMs: Long): List<IncidentEntity>

    @Query(
        """
        SELECT * FROM incidents
        WHERE opened_ms < :toMs AND last_ms >= :fromMs
        ORDER BY opened_ms, id
        """,
    )
    abstract fun observeEntitiesOverlapping(fromMs: Long, toMs: Long): Flow<List<IncidentEntity>>

    /** Incidents that overlap the range, ordered by opening time. */
    suspend fun incidentsOverlapping(fromMs: Long, toMs: Long): List<IncidentRow> =
        entitiesOverlapping(fromMs, toMs).map { it.toRow() }

    /** Incidents that overlap the range, again after each change to the incidents table. */
    fun observeIncidentsOverlapping(fromMs: Long, toMs: Long): Flow<List<IncidentRow>> =
        observeEntitiesOverlapping(fromMs, toMs).map { list -> list.map { it.toRow() } }
}
