package dev.nightjar.mast.app.wiring.sim

import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import kotlin.coroutines.cancellation.CancellationException

/**
 * Finds the `sims` row id of the SIM in a slot. The recorder adapters call it at write time, so
 * a sample or an event gets the id of the SIM that holds the slot now.
 */
fun interface SimIdLookup {
    /**
     * The id of the SIM in [slot] at [atMs] (UTC epoch milliseconds), or null when no SIM row is
     * known for it. [SimSlot.DEVICE] is not a SIM and always gives null.
     */
    suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long?
}

/** The part of the store that the SIM registry uses. Tests use an in-memory store. */
interface SimRowStore {
    /** Inserts the SIM, or updates the row with the same ICCID hash. Returns the row id. */
    suspend fun upsert(row: SimRow): Long

    /**
     * Gives the row [id] the ICCID hash [newHash] and keeps its id. Returns false when the store
     * cannot do it. The default returns false.
     */
    suspend fun rekey(id: Long, newHash: String): Boolean = false

    /** All SIM rows. */
    suspend fun all(): List<SimRow>

    /** See [EventDao.simIdForSlot]. */
    suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long?
}

/** The [SimRowStore] over the store event DAO. */
class EventDaoSimRowStore(private val dao: EventDao) : SimRowStore {
    override suspend fun upsert(row: SimRow): Long = dao.upsertSim(row)

    override suspend fun rekey(id: Long, newHash: String): Boolean = dao.rekeySim(id, newHash)

    override suspend fun all(): List<SimRow> = dao.observeSims().first()

    override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? = dao.simIdForSlot(slot, atMs)
}

/** What [SimRegistry.onEvent] did with one event. */
enum class SimUpdate {
    /** A new SIM row was written. */
    INSERTED,

    /** The row of a known SIM was updated: slot, last seen, active. */
    UPDATED,

    /** The SIM left its slot: the row has no slot and is not active. */
    REMOVED,

    /** The event is not a SIM change, or the change does not move a SIM. */
    IGNORED,

    /** The change needs a SIM identity or a slot that the event does not carry. */
    SKIPPED,
}

/** Receives registry problems. Never gets an identifier. */
fun interface SimRegistryLog {
    fun warn(message: String, error: Throwable?)
}

/**
 * Keeps one `sims` row per SIM, from the SIM change events.
 *
 * Each row is keyed by the hashed SIM serial number that the event carries (the identifier hasher
 * made it with the per-install salt). The raw serial number and subscriber identity never reach
 * this class. A SIM that comes back keeps its row, its first-seen time and its chip colour.
 *
 * - Inserted, serial changed, subscriber changed or eSIM profile enabled: the SIM takes the event
 *   slot. Any other row that held that slot loses it, so the slot lookup finds only this SIM.
 * - Removed, eSIM profile disabled or deleted: the row loses its slot and is no longer active.
 *   When the event has no hash, the row that holds the event slot is used.
 * - Other changes (for example an eSIM profile that was only downloaded) do not move a SIM.
 *
 * Events are handled one at a time.
 *
 * @param store the SIM rows.
 * @param log receives the problems of [run].
 */
class SimRegistry(
    private val store: SimRowStore,
    private val log: SimRegistryLog,
) : SimIdLookup {
    private val mutex = Mutex()

    override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? =
        if (slot.isDevice) null else store.simIdForSlot(slot, atMs)

    /** Handles every event of [events] until the flow ends. A failing event is logged and skipped. */
    suspend fun run(events: Flow<NormalizedEvent>) {
        events.collect { event ->
            try {
                onEvent(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("A SIM change could not be stored.", e)
            }
        }
    }

    /** Updates the SIM rows for one event. */
    suspend fun onEvent(event: NormalizedEvent): SimUpdate {
        val change = event.sim_changed ?: return SimUpdate.IGNORED
        val hash = hashOf(change)
        val slot = event.sim.takeIf { it >= 0 }
        val atMs = event.ts_wall_ms
        return mutex.withLock {
            when (change.change) {
                SimChanged.Change.CHANGE_INSERTED,
                SimChanged.Change.CHANGE_ICCID_CHANGED,
                SimChanged.Change.CHANGE_IMSI_CHANGED,
                SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED,
                -> when {
                    slot == null -> SimUpdate.SKIPPED
                    hash == null -> swapUnreadable(slot, atMs)
                    else -> takeSlot(hash, slot, atMs)
                }

                SimChanged.Change.CHANGE_REMOVED,
                SimChanged.Change.CHANGE_ESIM_PROFILE_DISABLED,
                SimChanged.Change.CHANGE_ESIM_PROFILE_DELETED,
                -> leaveSlot(hash, slot, atMs)

                SimChanged.Change.CHANGE_UNSPECIFIED,
                SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED,
                -> SimUpdate.IGNORED
            }
        }
    }

    /**
     * Writes the rows of the SIMs that [slots] shows in the phone now, at [atMs]. Each present SIM
     * with a valid serial number hash takes its slot, as an insert event would do. It never removes
     * a row: an absent slot, a SIM with no hash and the device slot are skipped, because a missing
     * reading is not proof that a SIM left. Returns the number of SIMs that took their slot.
     *
     * This gives the rows of the SIMs that did not change since the last run, which send no SIM
     * change event. No event is published.
     */
    suspend fun seed(slots: List<SimInfo>, atMs: Long): Int {
        var taken = 0
        for (info in slots.distinctBy { it.slot }) {
            if (info.slot.isDevice || !info.present) continue
            val hash = hexOf(info.iccidHash)
            val update = mutex.withLock {
                if (hash != null) seedKnown(hash, info.slot.index, atMs) else seedUnreadable(info.slot.index, atMs)
            }
            if (update != SimUpdate.SKIPPED) taken++
        }
        return taken
    }

    /**
     * A SIM whose serial number is readable now. When the slot holds a row of the stand-in kind
     * (see [seedUnreadable]), that row takes the real hash and keeps its id, so the samples and
     * cells recorded while the serial number was hidden stay with the SIM. A store that cannot
     * change a hash gives a new row instead.
     */
    private suspend fun seedKnown(hash: String, slot: Int, atMs: Long): SimUpdate {
        val rows = store.all()
        if (rows.none { it.iccidHash == hash }) {
            val stand = rows.firstOrNull { it.slot == slot && isStandIn(it.iccidHash) }
            if (stand != null) store.rekey(stand.id, hash)
        }
        return takeSlot(hash, slot, atMs)
    }

    /**
     * A SIM that is present but whose serial number cannot be read (no root, or the read fails).
     * The SIM gets a row under a stand-in key for its slot, so the recorder still has a SIM to
     * write its samples for. A real row that already holds the slot is never replaced: a missing
     * reading is not proof that the SIM left. The key holds no identifier.
     */
    private suspend fun seedUnreadable(slot: Int, atMs: Long): SimUpdate {
        val rows = store.all()
        if (rows.any { it.slot == slot && it.active && !isStandIn(it.iccidHash) }) return SimUpdate.SKIPPED
        val current = rows.firstOrNull { it.slot == slot && it.active && isStandIn(it.iccidHash) }
        return takeSlot(current?.iccidHash ?: newStandInKey(slot, rows, atMs), slot, atMs)
    }

    /**
     * A SIM change event with no readable serial number. A SIM that came or changed in a slot is a
     * new SIM, so the stand-in of the slot ends and a new stand-in starts: the history of the old SIM
     * stays with its own row. A real row at the slot is left as it is, because the event does not say
     * which SIM it is.
     */
    private suspend fun swapUnreadable(slot: Int, atMs: Long): SimUpdate {
        val rows = store.all()
        if (rows.any { it.slot == slot && it.active && !isStandIn(it.iccidHash) }) return SimUpdate.SKIPPED
        return takeSlot(newStandInKey(slot, rows, atMs), slot, atMs)
    }

    /** The stand-in key for a new unreadable SIM in [slot]: the plain key, or one with the time when it is used. */
    private fun newStandInKey(slot: Int, rows: List<SimRow>, atMs: Long): String {
        val plain = standInKey(slot)
        return if (rows.none { it.iccidHash == plain }) plain else "$plain:$atMs"
    }

    /**
     * Seeds the rows from each new state of [slots] until the flow ends: the current SIMs at start,
     * then each later state. A failing state is logged and the next one still runs.
     */
    suspend fun follow(slots: Flow<List<SimInfo>>, wallMs: () -> Long) {
        slots.distinctUntilChanged().collect { current ->
            try {
                seed(current, wallMs())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("The current SIMs could not be stored.", e)
            }
        }
    }

    private suspend fun takeSlot(hash: String, slot: Int, atMs: Long): SimUpdate {
        val rows = store.all()
        for (other in rows) {
            if (other.slot == slot && other.iccidHash != hash) {
                store.upsert(other.copy(slot = null, active = false))
            }
        }
        val known = rows.firstOrNull { it.iccidHash == hash }
        return if (known == null) {
            store.upsert(
                SimRow(
                    iccidHash = hash,
                    slot = slot,
                    chipColor = chipColorFor(slot),
                    firstSeenMs = atMs,
                    lastSeenMs = atMs,
                    active = true,
                ),
            )
            SimUpdate.INSERTED
        } else {
            store.upsert(known.copy(slot = slot, lastSeenMs = maxOf(known.lastSeenMs, atMs), active = true))
            SimUpdate.UPDATED
        }
    }

    private suspend fun leaveSlot(hash: String?, slot: Int?, atMs: Long): SimUpdate {
        val rows = store.all()
        val target = when {
            hash != null -> rows.firstOrNull { it.iccidHash == hash }
            slot != null -> rows.firstOrNull { it.slot == slot }
            else -> null
        } ?: return SimUpdate.SKIPPED
        store.upsert(target.copy(slot = null, active = false, lastSeenMs = maxOf(target.lastSeenMs, atMs)))
        return SimUpdate.REMOVED
    }

    companion object {
        /** Bytes of an identifier hash in the event contract. */
        const val HASH_BYTES: Int = 16

        /** The start of the stand-in key of a SIM whose serial number cannot be read. */
        const val STAND_IN_PREFIX: String = "slot:"

        /** The stand-in key of the SIM in [slot]. It is not a hash and cannot clash with one. */
        fun standInKey(slot: Int): String = STAND_IN_PREFIX + slot

        /** True when [hash] is a stand-in key. */
        fun isStandIn(hash: String): Boolean = hash.startsWith(STAND_IN_PREFIX)

        /** The chip colour key of the first SIM slot. */
        const val CHIP_SLOT_1: String = "sim_a"

        /** The chip colour key of the second and later SIM slots. */
        const val CHIP_SLOT_2: String = "sim_b"

        /** The chip colour key for a new SIM in [slot]. */
        fun chipColorFor(slot: Int): String = if (slot == 0) CHIP_SLOT_1 else CHIP_SLOT_2

        /** The lower-case hex of the serial number hash, or null when the event has no valid hash. */
        fun hashOf(change: SimChanged): String? = hexOf(change.iccid_hash)

        /** The lower-case hex of [hash], or null when it is missing or not [HASH_BYTES] long. */
        fun hexOf(hash: IdHash?): String? {
            val bytes = hash?.value_ ?: return null
            if (bytes.size != HASH_BYTES) return null
            return bytes.hex()
        }
    }
}
