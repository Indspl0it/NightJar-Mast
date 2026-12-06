package dev.nightjar.mast.store.towers

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter

/**
 * The `cell_days` table: one row for each cell and local calendar day on which the phone saw the
 * cell, with or without a position fix. The count of rows of a cell is the number of days that the
 * known-towers list uses. There is no foreign key: the days stay while the cell row or its
 * sightings age out.
 */
@Entity(
    tableName = "cell_days",
    primaryKeys = ["cell_key", "day"],
    indices = [Index(name = "idx_cell_days_ts", value = ["ts_ms"])],
)
data class CellDayEntity(
    @ColumnInfo(name = "cell_key") val cellKey: String,
    /** The local calendar day, as the day number since 1970-01-01 (`LocalDate.toEpochDay`). */
    @ColumnInfo(name = "day") val day: Long,
    /** The time of the first sighting of the cell on that day, in UTC epoch milliseconds. */
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
)

/**
 * The `tower_states` table: the state of a tower that stays until the user removes it. The app
 * stores its untrusted mark here (state untrusted, set by app). A user decision row (state known, set
 * by user) holds the time at which the user took the mark off or trusted the tower. An app mark never
 * changes after it is written; a decision row is replaced by an app mark from newer evidence. There
 * is no foreign key: the row must stay while the cell and tower rows age out.
 */
@Entity(tableName = "tower_states")
data class TowerStateEntity(
    @PrimaryKey @ColumnInfo(name = "cell_key") val cellKey: String,
    /** The stored key of a `TowerState`. */
    @ColumnInfo(name = "state") val state: String,
    /** The stored key of a `TowerStateSetter`. */
    @ColumnInfo(name = "set_by") val setBy: String,
    /** The text form of the `AreaKey` where the state was set, or null when no area was known. */
    @ColumnInfo(name = "area_key") val areaKey: String?,
    @ColumnInfo(name = "set_ms") val setMs: Long,
)

/**
 * The mark of this row, or null when the row is not valid: an unknown state or setter, a cell key
 * that is not canonical, or a negative time. A row that is not valid is never shown and never
 * counts as a mark.
 */
internal fun TowerStateEntity.toMark(): TowerStateMark? {
    val state = TowerState.fromKey(state) ?: return null
    val setter = TowerStateSetter.fromKey(setBy) ?: return null
    if (!CellKeys.isValid(cellKey) || setMs < 0) return null
    // An area text that does not parse is dropped: the mark stays, with no area.
    return TowerStateMark(cellKey, state, setter, areaKey?.let(AreaKey::parse), setMs)
}

internal fun TowerStateMark.toEntity(): TowerStateEntity =
    TowerStateEntity(cellKey = cellKey, state = state.key, setBy = setBy.key, areaKey = areaKey?.text, setMs = setAtMs)
