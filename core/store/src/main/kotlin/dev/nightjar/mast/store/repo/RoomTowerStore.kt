package dev.nightjar.mast.store.repo

import android.database.Cursor
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.core.api.store.TowerStore
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.store.db.NightJarDatabase
import nightjar.contract.v1.NetType
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The known towers over the `towers` table of the encrypted store.
 *
 * The table holds the towers that the phone saw (source "own") and the rows of downloaded region
 * packs. [upsertAll] writes own rows; pack rows come from the pack importer. When both exist for one
 * tower, [get] gives the own row.
 *
 * Network types: the table holds "gsm", "umts", "lte" and "nr". Both 5G types are stored as "nr"
 * and come back as [NetType.NET_TYPE_NR_SA]. [upsertAll] refuses any other network type, and [get]
 * of one gives null.
 *
 * [queryBox] lists the rows with a position in the box, by row ID, and handles a box that crosses
 * the 180th meridian. [count] counts each tower once, also when it has an own row and pack rows.
 */
@Singleton
class RoomTowerStore internal constructor(
    private val db: NightJarDatabase,
    private val towers: TowerDao,
) : TowerStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.towerDao())

    override suspend fun get(radio: NetType, mcc: Int, mnc: Int, area: Long, cid: Long): TowerRecord? {
        val key = radioKey(radio) ?: return null
        val args = arrayOf<Any?>(key, mcc, mnc, area, cid, TowerRow.SOURCE_OWN)
        return db.withTransaction { query(GET_SQL, args) { readRecord(it) }.firstOrNull() }
    }

    override suspend fun databasePosition(radio: NetType, mcc: Int, mnc: Int, area: Long, cid: Long): TowerRecord? {
        val key = radioKey(radio) ?: return null
        val args = arrayOf<Any?>(key, mcc, mnc, area, cid, TowerRow.SOURCE_OWN)
        return db.withTransaction { query(DATABASE_SQL, args) { readRecord(it) }.firstOrNull() }
    }

    override suspend fun queryBox(box: GeoBox, limit: Int): List<TowerRecord> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        // A box that crosses the 180th meridian covers west to 180 and -180 to east.
        val sql = if (box.west <= box.east) BOX_SQL else BOX_WRAPPED_SQL
        val args = arrayOf<Any?>(box.south, box.north, box.west, box.east, limit)
        return db.withTransaction { query(sql, args) { readRecord(it) } }
    }

    /**
     * @throws IllegalArgumentException when a record has a network type the table cannot hold.
     *   Nothing changes then.
     */
    override suspend fun upsertAll(records: List<TowerRecord>) {
        if (records.isEmpty()) return
        val rows = records.map { record ->
            val key = requireNotNull(radioKey(record.radio)) {
                "The tower table cannot hold the network type ${record.radio}"
            }
            record.toRow(key)
        }
        db.withTransaction {
            for (row in rows) towers.upsertTower(row)
        }
    }

    override suspend fun count(): Long = db.withTransaction {
        query(COUNT_SQL, emptyArray()) { it.getLong(0) }.firstOrNull() ?: 0L
    }

    private fun <T : Any> query(sql: String, args: Array<Any?>, read: (Cursor) -> T?): List<T> {
        val result = ArrayList<T>()
        db.openHelper.writableDatabase.query(sql, args).use { cursor ->
            while (cursor.moveToNext()) read(cursor)?.let { result += it }
        }
        return result
    }

    internal companion object {
        private const val COLUMNS: String =
            "id, radio, mcc, mnc, area, cid, lat, lon, range_m, samples, first_seen_ms, last_seen_ms, trust"

        /** The own row first, then the pack row with the lowest ID. */
        const val GET_SQL: String = "SELECT $COLUMNS FROM towers " +
            "WHERE radio = ? AND mcc = ? AND mnc = ? AND area = ? AND cid = ? " +
            "ORDER BY CASE WHEN source = ? THEN 0 ELSE 1 END, id LIMIT 1"

        /** The pack row with the lowest ID that has a position. Own rows never match. */
        const val DATABASE_SQL: String = "SELECT $COLUMNS FROM towers " +
            "WHERE radio = ? AND mcc = ? AND mnc = ? AND area = ? AND cid = ? AND source <> ? " +
            "AND lat IS NOT NULL AND lon IS NOT NULL ORDER BY id LIMIT 1"

        const val BOX_SQL: String = "SELECT $COLUMNS FROM towers " +
            "WHERE lat IS NOT NULL AND lon IS NOT NULL AND lat >= ? AND lat <= ? AND lon >= ? AND lon <= ? " +
            "ORDER BY id LIMIT ?"

        const val BOX_WRAPPED_SQL: String = "SELECT $COLUMNS FROM towers " +
            "WHERE lat IS NOT NULL AND lon IS NOT NULL AND lat >= ? AND lat <= ? AND (lon >= ? OR lon <= ?) " +
            "ORDER BY id LIMIT ?"

        const val COUNT_SQL: String = "SELECT COUNT(*) FROM (SELECT DISTINCT radio, mcc, mnc, area, cid FROM towers)"

        /** The `radio` value of [netType], or null when the table cannot hold it. */
        fun radioKey(netType: NetType): String? = when (netType) {
            NetType.NET_TYPE_GSM -> "gsm"
            NetType.NET_TYPE_UMTS -> "umts"
            NetType.NET_TYPE_LTE -> "lte"
            NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA -> "nr"
            else -> null
        }

        fun netTypeOf(radio: String): NetType? = when (radio) {
            "gsm" -> NetType.NET_TYPE_GSM
            "umts" -> NetType.NET_TYPE_UMTS
            "lte" -> NetType.NET_TYPE_LTE
            "nr" -> NetType.NET_TYPE_NR_SA
            else -> null
        }

        fun TowerRecord.toRow(radioKey: String): TowerRow = TowerRow(
            source = TowerRow.SOURCE_OWN,
            radio = radioKey,
            mcc = mcc,
            mnc = mnc,
            area = area,
            cid = cid,
            lat = lat,
            lon = lon,
            rangeM = rangeM,
            samples = samples,
            firstSeenMs = firstSeenMs,
            lastSeenMs = lastSeenMs,
            trust = trust,
        )

        /** The record of the cursor row in [COLUMNS] order, or null when the row breaks a record rule. */
        fun readRecord(cursor: Cursor): TowerRecord? {
            val radio = netTypeOf(cursor.getString(1) ?: return null) ?: return null
            return try {
                TowerRecord(
                    id = cursor.getLong(0),
                    radio = radio,
                    mcc = cursor.getInt(2),
                    mnc = cursor.getInt(3),
                    area = cursor.getLong(4),
                    cid = cursor.getLong(5),
                    lat = cursor.doubleOrNull(6),
                    lon = cursor.doubleOrNull(7),
                    rangeM = cursor.intOrNull(8),
                    samples = cursor.intOrNull(9),
                    firstSeenMs = cursor.longOrNull(10),
                    lastSeenMs = cursor.longOrNull(11),
                    trust = if (cursor.isNull(12)) null else cursor.getString(12),
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun Cursor.doubleOrNull(index: Int): Double? = if (isNull(index)) null else getDouble(index)

        private fun Cursor.intOrNull(index: Int): Int? = if (isNull(index)) null else getInt(index)

        private fun Cursor.longOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)
    }
}
