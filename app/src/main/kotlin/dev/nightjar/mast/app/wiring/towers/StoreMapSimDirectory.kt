package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.read.map.MapSimDirectory
import kotlinx.coroutines.flow.first

/**
 * The SIMs of the store for the map reads.
 *
 * - [simId] is the SIM registry lookup: the SIM in a slot at a time.
 * - [simIds] are the ids of all `sims` rows, also SIMs that are not in a slot now, the SIM of the
 *   default data subscription first and the others by id. The store does not record which SIM
 *   carried data in the past, so the data SIM now gives the network type of the path of the phone.
 *
 * @param dataSlot The slot of the SIM that carries data, or null when no SIM does.
 * @param clock The time that [dataSlot] is looked up at: the SIM in that slot now.
 */
internal class StoreMapSimDirectory(
    private val events: EventDao,
    private val lookup: SimIdLookup,
    private val dataSlot: () -> Int?,
    private val clock: () -> Long,
) : MapSimDirectory {

    override suspend fun simId(slot: SimSlot, atMs: Long): Long? = lookup.simIdForSlot(slot, atMs)

    /** One row read by id. A row with no slot (a negative slot) gives null and never throws. */
    override suspend fun slotOf(simId: Long): SimSlot? = events.slotForSimId(simId)

    override suspend fun simIds(): List<Long> {
        val all = events.observeSims().first().map { it.id }.distinct().sorted()
        val dataId = dataSlot()?.let { lookup.simIdForSlot(SimSlot(it), clock()) }
        return if (dataId != null && dataId in all) listOf(dataId) + all.filter { it != dataId } else all
    }
}
