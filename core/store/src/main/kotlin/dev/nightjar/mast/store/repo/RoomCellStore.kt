package dev.nightjar.mast.store.repo

import android.database.Cursor
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.db.NightJarDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The cell sightings over the `cell_sightings` table of the encrypted store.
 *
 * SIMs: the `sim_id` column points at the `sims` row of the SIM in the slot at the sighting time.
 * A sighting without a SIM, of the device, or of a slot with no `sims` row has no SIM row and
 * comes back with no SIM. A sighting comes back with the slot that its SIM holds now, or with no
 * SIM when that SIM was removed.
 *
 * [upsertSighting] replaces a stored sighting with the same cell key, role, SIM row and time. It
 * writes only the sighting; the `cells` aggregate belongs to the recorder writers.
 *
 * Ordering: every list is newest first, then by row ID, newest first. [history] is inclusive at
 * both ends. [queryBox] takes, for each cell, its newest sighting that has a position, and lists
 * those inside the box (edges included, also across the 180th meridian).
 */
@Singleton
class RoomCellStore internal constructor(
    private val db: NightJarDatabase,
    private val cells: CellDao,
    private val sims: EventDao,
) : CellStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.cellDao(), db.eventDao())

    override suspend fun upsertSighting(sighting: CellSighting) {
        db.withTransaction {
            val simId = sighting.sim?.takeUnless { it.isDevice }?.let { sims.simIdForSlot(it, sighting.tsMs) }
            db.openHelper.writableDatabase.compileStatement(DELETE_SAME_SQL).use { statement ->
                statement.bindString(1, sighting.cellKey)
                statement.bindString(2, sighting.role.key)
                statement.bindLong(3, sighting.tsMs)
                if (simId == null) statement.bindNull(4) else statement.bindLong(4, simId)
                statement.executeUpdateDelete()
            }
            cells.insertSightings(
                listOf(
                    CellSightingRow(
                        tsMs = sighting.tsMs,
                        simId = simId,
                        cellKey = sighting.cellKey,
                        role = sighting.role.key,
                        rsrp = sighting.rsrp,
                        lat = sighting.lat,
                        lon = sighting.lon,
                        accM = sighting.accM,
                    ),
                ),
            )
        }
    }

    override suspend fun get(cellKey: String, limit: Int): List<CellSighting> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        // Reads take no transaction: it would queue them behind the one write connection of the store.
        return query(LATEST_SQL, arrayOf<Any?>(cellKey, limit))
    }

    override suspend fun firstSighting(cellKey: String): CellSighting? =
        query(FIRST_SQL, arrayOf<Any?>(cellKey)).firstOrNull()

    override suspend fun seenDays(cellKey: String): Int = cells.seenDays(cellKey)

    override suspend fun seenDaysOf(cellKeys: Collection<String>): Map<String, Int> = cells.seenDaysOf(cellKeys)

    override suspend fun queryBox(box: GeoBox, limit: Int): List<CellSighting> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        val sql = if (box.west <= box.east) BOX_SQL else BOX_WRAPPED_SQL
        val args = arrayOf<Any?>(box.south, box.north, box.west, box.east, limit)
        return query(sql, args)
    }

    override suspend fun history(cellKey: String, fromMs: Long, toMs: Long): List<CellSighting> {
        if (fromMs > toMs) return emptyList()
        return query(HISTORY_SQL, arrayOf<Any?>(cellKey, fromMs, toMs))
    }

    private suspend fun query(sql: String, args: Array<Any?>): List<CellSighting> {
        val rows = ArrayList<CellSightingRow>()
        db.openHelper.readableDatabase.query(sql, args).use { cursor ->
            while (cursor.moveToNext()) rows += readRow(cursor)
        }
        val slots = HashMap<Long, SimSlot?>()
        return rows.mapNotNull { row ->
            val sim = row.simId?.let { id -> slots.getOrPut(id) { sims.slotForSimId(id) } }
            row.toSighting(sim)
        }
    }

    internal companion object {
        private const val COLUMNS: String = "id, ts_ms, sim_id, cell_key, role, rsrp, lat, lon, acc_m"
        private const val COLUMNS_S: String =
            "s.id, s.ts_ms, s.sim_id, s.cell_key, s.role, s.rsrp, s.lat, s.lon, s.acc_m"

        const val DELETE_SAME_SQL: String =
            "DELETE FROM cell_sightings WHERE cell_key = ? AND role = ? AND ts_ms = ? AND sim_id IS ?"

        const val LATEST_SQL: String =
            "SELECT $COLUMNS FROM cell_sightings WHERE cell_key = ? ORDER BY ts_ms DESC, id DESC LIMIT ?"

        /** The oldest sighting of a cell. */
        const val FIRST_SQL: String =
            "SELECT $COLUMNS FROM cell_sightings WHERE cell_key = ? ORDER BY ts_ms ASC, id ASC LIMIT 1"

        const val HISTORY_SQL: String = "SELECT $COLUMNS FROM cell_sightings " +
            "WHERE cell_key = ? AND ts_ms >= ? AND ts_ms <= ? ORDER BY ts_ms DESC, id DESC"

        /** The newest positioned sighting of each cell. */
        private const val NEWEST_POSITIONED: String = "SELECT $COLUMNS_S FROM cell_sightings s " +
            "WHERE s.lat IS NOT NULL AND s.lon IS NOT NULL AND s.id = (" +
            "SELECT s2.id FROM cell_sightings s2 WHERE s2.cell_key = s.cell_key " +
            "AND s2.lat IS NOT NULL AND s2.lon IS NOT NULL ORDER BY s2.ts_ms DESC, s2.id DESC LIMIT 1)"

        const val BOX_SQL: String = "$NEWEST_POSITIONED AND s.lat >= ? AND s.lat <= ? " +
            "AND s.lon >= ? AND s.lon <= ? ORDER BY s.ts_ms DESC, s.id DESC LIMIT ?"

        const val BOX_WRAPPED_SQL: String = "$NEWEST_POSITIONED AND s.lat >= ? AND s.lat <= ? " +
            "AND (s.lon >= ? OR s.lon <= ?) ORDER BY s.ts_ms DESC, s.id DESC LIMIT ?"

        /** The row of the cursor in [COLUMNS] order. */
        fun readRow(cursor: Cursor): CellSightingRow = CellSightingRow(
            id = cursor.getLong(0),
            tsMs = cursor.getLong(1),
            simId = if (cursor.isNull(2)) null else cursor.getLong(2),
            cellKey = cursor.getString(3).orEmpty(),
            role = cursor.getString(4).orEmpty(),
            rsrp = if (cursor.isNull(5)) null else cursor.getDouble(5),
            lat = if (cursor.isNull(6)) null else cursor.getDouble(6),
            lon = if (cursor.isNull(7)) null else cursor.getDouble(7),
            accM = if (cursor.isNull(8)) null else cursor.getDouble(8),
        )

        /** The sighting of this row, or null when the role is unknown or a value breaks a sighting rule. */
        fun CellSightingRow.toSighting(sim: SimSlot?): CellSighting? {
            val role = CellRole.fromKey(role) ?: return null
            return try {
                CellSighting(
                    tsMs = tsMs,
                    sim = sim,
                    cellKey = cellKey,
                    role = role,
                    rsrp = rsrp,
                    lat = lat,
                    lon = lon,
                    accM = accM,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
