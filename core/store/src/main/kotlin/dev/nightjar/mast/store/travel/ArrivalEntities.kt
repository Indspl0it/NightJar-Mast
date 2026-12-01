package dev.nightjar.mast.store.travel

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * The `arrival_entries` table: one time when the phone arrived in a new place. It holds no
 * position, only the mobile country code and a place name when the phone knows one.
 */
@Entity(
    tableName = "arrival_entries",
    indices = [Index(name = "idx_arrival_ts", value = ["ts_ms"])],
)
data class ArrivalEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    /** The SIM slot, counted from zero. No foreign key: a slot value, not a sims row. */
    @ColumnInfo(name = "sim_id") val simId: Int,
    @ColumnInfo(name = "mcc") val mcc: String,
    /** An ISO 3166 region code (the reader names it in its own language) or a place name; null when unknown. */
    @ColumnInfo(name = "place_name") val placeName: String?,
    /** `new_country` or `far_away`. */
    @ColumnInfo(name = "reason") val reason: String,
    @ColumnInfo(name = "off_minutes") val offMinutes: Long,
)

/** Room access to `arrival_entries`. A range is half open: `[fromMs, toMs)`. */
@Dao
abstract class RoomArrivalDao {
    @Insert
    abstract suspend fun insert(entity: ArrivalEntity): Long

    @Query("SELECT * FROM arrival_entries WHERE ts_ms >= :fromMs AND ts_ms < :toMs ORDER BY ts_ms, id")
    abstract suspend fun between(fromMs: Long, toMs: Long): List<ArrivalEntity>
}
