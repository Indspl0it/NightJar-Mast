package dev.nightjar.mast.app.wiring.snapshot

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.enforcement.snapshot.StockSnapshotCoordinator
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okio.ByteString

/**
 * Starts the stock snapshot from the two events that can change its answer. Nothing runs on a
 * timer, and a failed run waits for the next event.
 *
 * - A new bridge session: the coordinator asks the status, starts the snapshot when the bridge has
 *   none, and takes the snapshot of each SIM that is in the phone.
 * - A SIM in a slot: one that shows up for the first time gets its snapshot if it has none yet,
 *   and one that was swapped for another card gets a new snapshot.
 *
 * @param health the bridge connection state.
 * @param slots the state of each SIM slot.
 */
class StockSnapshotTrigger(
    private val health: Flow<BridgeHealth>,
    private val slots: Flow<List<SimInfo>>,
    private val coordinator: StockSnapshotCoordinator,
) {
    /** A SIM event: [swapped] is true when another card replaced the one that the slot had. */
    internal data class SimEvent(val slot: Int, val swapped: Boolean)

    /** Runs until the caller cancels it. */
    suspend fun run() {
        coroutineScope {
            launch { upSessions().collect { coordinator.onBridgeUp() } }
            launch {
                health.map { it.state == BridgeState.UP }.distinctUntilChanged().collect { up ->
                    if (!up) coordinator.onBridgeDown()
                }
            }
            launch {
                simEvents().collect {
                    if (it.swapped) coordinator.onSimChanged(it.slot) else coordinator.onSimAdded(it.slot)
                }
            }
        }
    }

    /** One element for each bridge session that reaches the up state. */
    internal fun upSessions(): Flow<Long> = health
        .map { if (it.state == BridgeState.UP) it.sessionId ?: 0L else null }
        .distinctUntilChanged()
        .filterNotNull()

    /**
     * The SIM events. The card of a slot is known by its keyed identity hash. A card whose identity
     * cannot be read now (for example a PIN prompt) counts as unchanged: the last readable identity
     * of the slot stays, and only a readable identity that differs from it is a swap. A card that
     * leaves and comes back with the same identity is no event.
     */
    internal fun simEvents(): Flow<SimEvent> = flow {
        val seen = HashMap<Int, ByteString?>()
        slots.collect { list ->
            for (info in list.filter { it.present }) {
                val slot = info.slot.index
                val id = info.iccidHash?.value_
                val known = slot in seen
                val before = seen[slot]
                when {
                    !known -> {
                        seen[slot] = id
                        emit(SimEvent(slot, swapped = false))
                    }
                    id != null && before == null -> seen[slot] = id
                    id != null && before != id -> {
                        seen[slot] = id
                        emit(SimEvent(slot, swapped = true))
                    }
                }
            }
        }
    }
}
