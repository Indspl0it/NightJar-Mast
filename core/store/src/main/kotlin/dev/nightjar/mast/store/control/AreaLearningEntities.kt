package dev.nightjar.mast.store.control

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.api.AreaDayRow
import dev.nightjar.mast.store.api.BaselineHeldRow

/**
 * One day that a SIM was seen in one area. The phone is learned in an area after enough distinct
 * days. There is no foreign key: the days must stay while a SIM row changes.
 */
@Entity(tableName = "area_learning", primaryKeys = ["iccid_hash", "area_key", "day"])
data class AreaLearningEntity(
    @ColumnInfo(name = "iccid_hash")
    val iccidHash: String,
    @ColumnInfo(name = "area_key")
    val areaKey: String,
    @ColumnInfo(name = "day")
    val day: Long,
)

/**
 * One sample that the baseline store holds aside while an incident is open on its SIM. The row ID
 * is chosen by the baseline store, so the column is a plain primary key.
 */
@Entity(tableName = "baseline_held")
data class BaselineHeldEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "iccid_hash")
    val iccidHash: String,
    @ColumnInfo(name = "kind")
    val kind: Int,
    @ColumnInfo(name = "plmn")
    val plmn: String,
    @ColumnInfo(name = "metric")
    val metric: String,
    @ColumnInfo(name = "cluster")
    val cluster: String?,
    @ColumnInfo(name = "value_a")
    val valueA: Long,
    @ColumnInfo(name = "value_b")
    val valueB: Long,
    @ColumnInfo(name = "value_c")
    val valueC: Long,
    @ColumnInfo(name = "tainted")
    val tainted: Boolean,
    @ColumnInfo(name = "waiting_for")
    val waitingFor: String,
)

internal fun AreaLearningEntity.toRow(): AreaDayRow = AreaDayRow(iccidHash = iccidHash, areaKey = areaKey, day = day)

internal fun AreaDayRow.toEntity(): AreaLearningEntity =
    AreaLearningEntity(iccidHash = iccidHash, areaKey = areaKey, day = day)

internal fun BaselineHeldEntity.toRow(): BaselineHeldRow = BaselineHeldRow(
    id = id,
    iccidHash = iccidHash,
    kind = kind,
    plmn = plmn,
    metric = metric,
    cluster = cluster,
    valueA = valueA,
    valueB = valueB,
    valueC = valueC,
    tainted = tainted,
    waitingFor = waitingFor,
)

internal fun BaselineHeldRow.toEntity(): BaselineHeldEntity = BaselineHeldEntity(
    id = id,
    iccidHash = iccidHash,
    kind = kind,
    plmn = plmn,
    metric = metric,
    cluster = cluster,
    valueA = valueA,
    valueB = valueB,
    valueC = valueC,
    tainted = tainted,
    waitingFor = waitingFor,
)
