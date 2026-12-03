package dev.nightjar.mast.store.radio

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Upsert
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.SibNeighbourListRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [SampleDao] on `cell_samples`, `cell_sample_rollups`, `neighbour_reports`,
 * `sib_neighbour_lists` and `net_type_spans`.
 *
 * Ranges are half open: a row is in `[fromMs, toMs)`. A span overlaps the range when it starts
 * before `toMs` and has no end or ends at or after `fromMs`.
 */
@Dao
abstract class RoomSampleDao : SampleDao {

    @Insert
    abstract suspend fun insertSampleEntities(entities: List<CellSampleEntity>): List<Long>

    @Query(
        "SELECT * FROM cell_samples WHERE sim_id = :simId AND ts_ms >= :fromMs AND ts_ms < :toMs " +
            "ORDER BY ts_ms, id",
    )
    abstract suspend fun sampleEntities(simId: Long, fromMs: Long, toMs: Long): List<CellSampleEntity>

    @Query("SELECT * FROM cell_samples WHERE sim_id = :simId AND ts_ms < :beforeMs ORDER BY ts_ms DESC, id DESC LIMIT 1")
    abstract suspend fun lastSampleEntityBefore(simId: Long, beforeMs: Long): CellSampleEntity?

    override suspend fun lastSampleBefore(simId: Long, beforeMs: Long): CellSampleRow? =
        lastSampleEntityBefore(simId, beforeMs)?.toRow()

    @Upsert
    abstract suspend fun upsertRollupEntities(entities: List<CellSampleRollupEntity>)

    @Query(
        "SELECT * FROM cell_sample_rollups WHERE sim_id = :simId AND minute_ms >= :fromMs AND minute_ms < :toMs " +
            "ORDER BY minute_ms",
    )
    abstract suspend fun rollupEntities(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRollupEntity>

    @Insert
    abstract suspend fun insertNeighbourReportEntities(entities: List<NeighbourReportEntity>): List<Long>

    @Query(
        "SELECT * FROM neighbour_reports WHERE sim_id = :simId AND ts_ms >= :fromMs AND ts_ms < :toMs " +
            "ORDER BY ts_ms, id",
    )
    abstract suspend fun neighbourReportEntities(simId: Long, fromMs: Long, toMs: Long): List<NeighbourReportEntity>

    @Insert
    abstract suspend fun insertSibListEntities(entities: List<SibNeighbourListEntity>): List<Long>

    @Query(
        "SELECT * FROM sib_neighbour_lists WHERE serving_cell_key = :servingCellKey " +
            "ORDER BY ts_ms DESC, id DESC LIMIT 1",
    )
    abstract suspend fun latestSibListEntity(servingCellKey: String): SibNeighbourListEntity?

    @Insert
    abstract suspend fun insertSpanEntity(entity: NetTypeSpanEntity): Long

    @Query("UPDATE net_type_spans SET end_ms = :endMs WHERE id = :id")
    abstract suspend fun closeSpanEntity(id: Long, endMs: Long): Int

    @Query(
        "SELECT * FROM net_type_spans WHERE sim_id = :simId AND end_ms IS NULL " +
            "ORDER BY start_ms DESC, id DESC LIMIT 1",
    )
    abstract suspend fun openSpanEntity(simId: Long): NetTypeSpanEntity?

    /**
     * Spans of one SIM that overlap the range, ordered by start.
     *
     * The query has two parts, so both use the (sim_id, start_ms) index and the cost depends on
     * the rows returned, not on the days of history:
     * 1. Spans that start inside the range.
     * 2. The last span that starts before the range, when it is still open or ends inside the range.
     *
     * Part 2 reads one row only. This is correct because the writer keeps the spans of one SIM
     * in sequence: it closes the previous span before it opens the next one.
     */
    @Query(
        "SELECT * FROM net_type_spans WHERE sim_id = :simId AND start_ms >= :fromMs AND start_ms < :toMs " +
            "UNION ALL " +
            "SELECT * FROM (SELECT * FROM net_type_spans WHERE sim_id = :simId AND start_ms < :fromMs " +
            "ORDER BY start_ms DESC, id DESC LIMIT 1) WHERE end_ms IS NULL OR end_ms >= :fromMs " +
            "ORDER BY start_ms, id",
    )
    abstract suspend fun spanEntities(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanEntity>

    /** The same query as [spanEntities], as a flow that emits again when `net_type_spans` changes. */
    @Query(
        "SELECT * FROM net_type_spans WHERE sim_id = :simId AND start_ms >= :fromMs AND start_ms < :toMs " +
            "UNION ALL " +
            "SELECT * FROM (SELECT * FROM net_type_spans WHERE sim_id = :simId AND start_ms < :fromMs " +
            "ORDER BY start_ms DESC, id DESC LIMIT 1) WHERE end_ms IS NULL OR end_ms >= :fromMs " +
            "ORDER BY start_ms, id",
    )
    abstract fun observeSpanEntities(simId: Long, fromMs: Long, toMs: Long): Flow<List<NetTypeSpanEntity>>

    override suspend fun insertSamples(rows: List<CellSampleRow>): List<Long> =
        insertSampleEntities(rows.map { it.toEntity() })

    override suspend fun samples(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRow> =
        sampleEntities(simId, fromMs, toMs).map { it.toRow() }

    /**
     * The rows whose network type, NR state or serving cell differs from the row before them (null
     * safe), and the first row of the range. The window runs over the index on SIM and time, and
     * only the rows that changed come back. A raw query, so that the SQL is checked on a real
     * database in the tests and not by the compile-time parser of window functions.
     */
    @RawQuery
    abstract suspend fun changeSampleEntities(query: SupportSQLiteQuery): List<CellSampleEntity>

    override suspend fun changeSamples(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRow> {
        if (toMs <= fromMs) return emptyList()
        return changeSampleEntities(SimpleSQLiteQuery(CHANGE_SAMPLES_SQL, arrayOf<Any>(simId, fromMs, toMs)))
            .map { it.toRow() }
    }

    /** The lowest-id sample of each cell in the range: one row per cell, never the whole range. */
    @Query(
        "SELECT * FROM cell_samples WHERE id IN (" +
            "SELECT MIN(id) FROM cell_samples WHERE sim_id = :simId AND ts_ms >= :fromMs AND ts_ms < :toMs " +
            "AND cell_key IS NOT NULL GROUP BY cell_key) " +
            "ORDER BY ts_ms, id LIMIT :limit",
    )
    abstract suspend fun firstSampleEntitiesByCell(simId: Long, fromMs: Long, toMs: Long, limit: Int): List<CellSampleEntity>

    override suspend fun firstSamplesByCell(simId: Long, fromMs: Long, toMs: Long, limit: Int): List<CellSampleRow> {
        if (limit <= 0 || toMs <= fromMs) return emptyList()
        return firstSampleEntitiesByCell(simId, fromMs, toMs, limit).map { it.toRow() }
    }

    /** Distinct bucket starts, from the samples and from the minute rollups. Reads no row data. */
    @Query(
        "SELECT DISTINCT (ts_ms / :bucketMs) * :bucketMs FROM cell_samples " +
            "WHERE sim_id = :simId AND ts_ms >= :fromMs AND ts_ms < :toMs " +
            "UNION " +
            "SELECT DISTINCT (minute_ms / :bucketMs) * :bucketMs FROM cell_sample_rollups " +
            "WHERE sim_id = :simId AND minute_ms >= :fromMs AND minute_ms < :toMs " +
            "ORDER BY 1",
    )
    abstract suspend fun bucketStarts(simId: Long, fromMs: Long, toMs: Long, bucketMs: Long): List<Long>

    override suspend fun activeBuckets(simId: Long, fromMs: Long, toMs: Long, bucketMs: Long): List<Long> {
        require(bucketMs > 0) { "A bucket must be longer than 0 ms: $bucketMs" }
        if (toMs <= fromMs) return emptyList()
        return bucketStarts(simId, fromMs, toMs, bucketMs)
    }

    override suspend fun upsertRollups(rows: List<CellSampleRollupRow>) =
        upsertRollupEntities(rows.map { it.toEntity() })

    override suspend fun rollups(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRollupRow> =
        rollupEntities(simId, fromMs, toMs).map { it.toRow() }

    override suspend fun insertNeighbourReports(rows: List<NeighbourReportRow>): List<Long> =
        insertNeighbourReportEntities(rows.map { it.toEntity() })

    override suspend fun neighbourReports(simId: Long, fromMs: Long, toMs: Long): List<NeighbourReportRow> =
        neighbourReportEntities(simId, fromMs, toMs).map { it.toRow() }

    override suspend fun insertSibLists(rows: List<SibNeighbourListRow>): List<Long> =
        insertSibListEntities(rows.map { it.toEntity() })

    override suspend fun latestSibList(servingCellKey: String): SibNeighbourListRow? =
        latestSibListEntity(servingCellKey)?.toRow()

    override suspend fun insertSpan(row: NetTypeSpanRow): Long = insertSpanEntity(row.toEntity())

    override suspend fun closeSpan(id: Long, endMs: Long): Boolean = closeSpanEntity(id, endMs) > 0

    override suspend fun openSpan(simId: Long): NetTypeSpanRow? = openSpanEntity(simId)?.toRow()

    override suspend fun spans(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanRow> =
        spanEntities(simId, fromMs, toMs).map { it.toRow() }

    /** [spans] as a flow. Used by the network-type strip. */
    fun observeSpans(simId: Long, fromMs: Long, toMs: Long): Flow<List<NetTypeSpanRow>> =
        observeSpanEntities(simId, fromMs, toMs).map { list -> list.map { it.toRow() } }.distinctUntilChanged()
}

/**
 * The rows of one SIM and range whose network type, NR state or serving cell differs from the row
 * before (null safe), and the first row. Bind: SIM id, from (inclusive), to (exclusive).
 */
private const val CHANGE_SAMPLES_SQL: String =
    "SELECT * FROM cell_samples WHERE id IN (" +
        "SELECT id FROM (" +
        "SELECT id, " +
        "ROW_NUMBER() OVER (ORDER BY ts_ms, id) AS rn, " +
        "net_type AS cur_net, LAG(net_type) OVER (ORDER BY ts_ms, id) AS prev_net, " +
        "nr_state AS cur_nr, LAG(nr_state) OVER (ORDER BY ts_ms, id) AS prev_nr, " +
        "cell_key AS cur_key, LAG(cell_key) OVER (ORDER BY ts_ms, id) AS prev_key " +
        "FROM cell_samples WHERE sim_id = ? AND ts_ms >= ? AND ts_ms < ?) " +
        "WHERE rn = 1 OR cur_net IS NOT prev_net OR cur_nr IS NOT prev_nr OR cur_key IS NOT prev_key) " +
        "ORDER BY ts_ms, id"
