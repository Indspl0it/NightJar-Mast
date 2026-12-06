package dev.nightjar.mast.store.incidents

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Query

/**
 * The `info_daily_counts` table: the daily count of the Info incidents that aged out.
 *
 * Retention keeps the full detail of an Info incident for 7 days. Then it adds the incident to one
 * row here and deletes the incident with its findings and links. One row holds every Info incident
 * of one type, for one SIM set, that started on one local calendar day. The retention rule of the
 * table deletes the row 1 year after its last time.
 *
 * The columns `start_ms` and `end_ms` are the span of the row. These names let the retention rules
 * keep a row that a pin overlaps.
 */
@Entity(
    tableName = "info_daily_counts",
    primaryKeys = ["day", "kind", "sims"],
    indices = [Index(name = "idx_info_daily_end", value = ["end_ms"])],
)
data class InfoDailyCountEntity(
    /** The local calendar day in ISO form, for example `2026-01-31`. Set when the row was made. */
    @ColumnInfo(name = "day") val day: String,
    /** The incident type key. */
    @ColumnInfo(name = "kind") val kind: String,
    /** The SIM slots, ascending and joined by commas. The empty text is device-wide. */
    @ColumnInfo(name = "sims") val sims: String,
    /** The number of findings that the folded incidents held. At least 1. */
    @ColumnInfo(name = "finding_count") val findingCount: Long,
    /** The start of the first folded incident, in wall-clock milliseconds. */
    @ColumnInfo(name = "start_ms") val startMs: Long,
    /** The time of the last finding of the folded incidents. Not before `start_ms`. */
    @ColumnInfo(name = "end_ms") val endMs: Long,
)

/** Room reads of `info_daily_counts`. The retention executor writes the table with plain SQL. */
@Dao
abstract class RoomInfoDailyCountDao {

    /** The rows of the days from [fromDay] to [toDay] (ISO dates, both inclusive), newest day first. */
    @Query(
        "SELECT * FROM info_daily_counts WHERE day >= :fromDay AND day <= :toDay " +
            "ORDER BY day DESC, end_ms DESC, kind, sims",
    )
    abstract suspend fun between(fromDay: String, toDay: String): List<InfoDailyCountEntity>
}
