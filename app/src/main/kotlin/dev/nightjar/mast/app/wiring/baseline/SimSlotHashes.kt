package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The ICCID hash of the SIM in each slot now, read without blocking.
 *
 * The baselines are keyed by the hashed SIM serial number, but analyzers know only the slot. This
 * keeps the last SIM rows in memory so a lookup on the event path never waits for the database.
 * Only active rows with a slot count. A slot that two active rows claim is ambiguous and has no
 * hash, so a baseline of the wrong SIM is never used. Before the first rows arrive, and after the
 * row flow fails, no slot has a hash.
 */
class SimSlotHashes {
    private val state = MutableStateFlow<Map<Int, String>?>(null)

    /** The hash of each slot that has one, or null before the first rows and after a failure. */
    val slots: StateFlow<Map<Int, String>?> = state.asStateFlow()

    /** The hash of the SIM in [slot], or null when the slot is empty, ambiguous or not known yet. */
    fun hashFor(slot: SimSlot): String? = if (slot.isDevice) null else state.value?.get(slot.index)

    /** Replaces the slot map from [rows]. */
    fun update(rows: List<SimRow>) {
        val claims = rows.filter { it.active && it.slot != null && it.iccidHash.isNotEmpty() }
            .groupBy { it.slot }
        state.value = buildMap {
            for ((slot, owners) in claims) {
                val hashes = owners.map { it.iccidHash }.distinct()
                if (slot != null && hashes.size == 1) put(slot, hashes.first())
            }
        }
    }

    /**
     * Follows [rows] until the flow ends. When the flow fails, the map is cleared before the
     * error goes up, so no stale slot keeps its hash.
     */
    suspend fun follow(rows: Flow<List<SimRow>>) {
        try {
            rows.collect { update(it) }
        } catch (e: Throwable) {
            state.value = null
            throw e
        }
    }
}
