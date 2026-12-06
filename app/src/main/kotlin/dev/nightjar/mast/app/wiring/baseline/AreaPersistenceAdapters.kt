package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.area.AreaDay
import dev.nightjar.mast.baseline.area.AreaLearningPersistence
import dev.nightjar.mast.baseline.area.AreaRef
import dev.nightjar.mast.baseline.store.HeldRow
import dev.nightjar.mast.baseline.store.HeldSamplePersistence
import dev.nightjar.mast.store.api.AreaDayRef
import dev.nightjar.mast.store.api.AreaDayRow
import dev.nightjar.mast.store.api.AreaLearningDao
import dev.nightjar.mast.store.api.BaselineHeldDao
import dev.nightjar.mast.store.api.BaselineHeldRow

/** Keeps the area days of [dev.nightjar.mast.baseline.area.AreaLearning] in the `area_learning` table. */
class DaoAreaLearningPersistence(private val dao: AreaLearningDao) : AreaLearningPersistence {
    override suspend fun loadSim(iccidHash: String): List<AreaDay> =
        dao.forSim(iccidHash).map { AreaDay(it.iccidHash, it.areaKey, it.day) }

    override suspend fun apply(deletes: Collection<AreaRef>, inserts: Collection<AreaDay>) {
        dao.apply(
            deleteAreas = deletes.map { AreaDayRef(it.iccidHash, it.areaKey) },
            inserts = inserts.map { AreaDayRow(it.iccidHash, it.areaKey, it.day) },
        )
    }

    override suspend fun deleteSim(iccidHash: String): Int = dao.deleteSim(iccidHash)

    override suspend fun purge(keepSims: Collection<String>, beforeDay: Long): Int = dao.purge(keepSims, beforeDay)
}

/** Keeps the held samples of the baseline store in the `baseline_held` table. */
class DaoHeldSamplePersistence(private val dao: BaselineHeldDao) : HeldSamplePersistence {
    override suspend fun apply(deleteIds: Collection<Long>, upserts: List<HeldRow>) {
        dao.apply(deleteIds, upserts.map(::toStored))
    }

    override suspend fun loadAll(): List<HeldRow> = dao.all().map(::toHeld)

    internal companion object {
        fun toStored(row: HeldRow): BaselineHeldRow = BaselineHeldRow(
            id = row.id,
            iccidHash = row.iccidHash,
            kind = row.kind,
            plmn = row.plmn,
            metric = row.metric,
            cluster = row.cluster,
            valueA = row.a,
            valueB = row.b,
            valueC = row.c,
            tainted = row.tainted,
            waitingFor = row.waitingFor.joinToString(","),
        )

        /** A saved row as the store reads it. A part of the incident list that is not a number is left out. */
        fun toHeld(row: BaselineHeldRow): HeldRow = HeldRow(
            id = row.id,
            iccidHash = row.iccidHash,
            kind = row.kind,
            plmn = row.plmn,
            metric = row.metric,
            cluster = row.cluster,
            a = row.valueA,
            b = row.valueB,
            c = row.valueC,
            tainted = row.tainted,
            waitingFor = row.waitingFor.split(',').mapNotNull { it.trim().toLongOrNull() },
        )
    }
}
