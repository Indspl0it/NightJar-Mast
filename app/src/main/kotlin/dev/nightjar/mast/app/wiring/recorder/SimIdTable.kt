package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maps a SIM slot to the id of its `sims` row, without suspending, so a writer port can fill the
 * `sim_id` foreign key when it queues a row.
 *
 * The SIM registry's [SimIdLookup] gives the id of the SIM in a slot, but it suspends, and the
 * writer ports must not. So this table keeps the lookup's answers in memory. Each time the `sims`
 * rows change (see [follow]), it asks the lookup again for every slot that a row holds. A slot
 * with no row has no id. A slot out of range is left out, so the slot map holds at most
 * [MAX_SLOTS] entries. When the lookup throws for a slot, that slot keeps its earlier id.
 */
@Singleton
class SimIdTable @Inject constructor(private val lookup: SimIdLookup) {

    private val ids = AtomicReference<Map<Int, Long>>(emptyMap())
    private val all = AtomicReference<Set<Long>>(emptySet())
    private val loaded = CompletableDeferred<Unit>()

    @Volatile
    private var gaveUp = false

    /**
     * Waits until the table has read the `sims` rows once, at most [timeoutMs]. Returns false on
     * the timeout: the table may still be empty. After one timeout it no longer waits, so a store
     * that never answers slows only the first caller.
     */
    suspend fun awaitLoaded(timeoutMs: Long = DEFAULT_LOAD_WAIT_MS): Boolean {
        if (loaded.isCompleted) return true
        if (gaveUp) return false
        val done = withTimeoutOrNull(timeoutMs) { loaded.await() } != null
        if (!done) gaveUp = true
        return done
    }

    /** The `sims` row id of [slot], or null when the slot is device-wide or has no row. */
    fun simId(slot: Int): Long? = if (slot < 0) null else ids.get()[slot]

    /** The slots that have a `sims` row, with their row ids. */
    fun slots(): Map<Int, Long> = ids.get()

    /** The ids of all `sims` rows, also of SIMs that are not in a slot now. At most [MAX_ROWS]. */
    fun allIds(): Set<Long> = all.get()

    /**
     * Rebuilds the table from all [rows] of the `sims` table: the slot ids from the lookup at
     * [atMs] (wall-clock milliseconds), and the list of all row ids.
     */
    suspend fun update(rows: List<SimRow>, atMs: Long) {
        val before = ids.get()
        val slots = rows.mapNotNull { it.slot }.filter { it in 0 until MAX_SLOTS }.distinct()
        val next = HashMap<Int, Long>(slots.size)
        for (slot in slots) {
            val id = try {
                lookup.simIdForSlot(SimSlot(slot), atMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                before[slot]
            }
            if (id != null && id > 0L) next[slot] = id
        }
        ids.set(next)
        // The newest rows first, so the cap leaves out the oldest SIMs.
        all.set(
            rows.asSequence()
                .filter { it.id > 0L }
                .sortedByDescending { it.lastSeenMs }
                .map { it.id }
                .distinct()
                .take(MAX_ROWS)
                .toSet(),
        )
        loaded.complete(Unit)
    }

    /** Follows the `sims` table until the calling coroutine is cancelled. [wallMs] is the wall clock. */
    suspend fun follow(dao: EventDao, wallMs: () -> Long) {
        dao.observeSims().collect { update(it, wallMs()) }
    }

    companion object {
        /** The largest number of SIM slots that the table maps. */
        const val MAX_SLOTS: Int = 8

        /** The largest number of `sims` rows that [allIds] gives. */
        const val MAX_ROWS: Int = 64

        /** The longest default wait for the first read of the `sims` rows. */
        const val DEFAULT_LOAD_WAIT_MS: Long = 5_000L
    }
}
