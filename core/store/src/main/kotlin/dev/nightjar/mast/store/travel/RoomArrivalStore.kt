package dev.nightjar.mast.store.travel

import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.db.NightJarDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [ArrivalStore] over the `arrival_entries` table of the encrypted store.
 *
 * A record of the device slot is stored under slot -1; readers get it back as the device.
 */
@Singleton
class RoomArrivalStore internal constructor(private val dao: RoomArrivalDao) : ArrivalStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db.arrivalDao())

    override suspend fun add(record: ArrivalRecord) {
        dao.insert(
            ArrivalEntity(
                id = 0,
                tsMs = record.atMs,
                simId = record.sim.index,
                mcc = record.mcc,
                placeName = record.placeName?.takeIf { it.isNotBlank() },
                reason = record.reason,
                offMinutes = record.offMinutes,
            ),
        )
    }

    override suspend fun between(fromMs: Long, toMs: Long): List<ArrivalRecord> =
        dao.between(fromMs, toMs).map {
            ArrivalRecord(
                atMs = it.tsMs,
                sim = SimSlot(it.simId),
                mcc = it.mcc,
                placeName = it.placeName,
                reason = it.reason,
                offMinutes = it.offMinutes,
            )
        }
}
