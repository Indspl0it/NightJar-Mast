package dev.nightjar.mast.enforcement.mechanisms.selection

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarCell
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarResult
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellBarPort
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.SelectionSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The channels of the cells that the phone saw lately, from the cell history. */
fun interface CellHistory {
    /** The channels (EARFCN or NR-ARFCN) of the cells of [netType] that the phone saw since [sinceMs]. */
    suspend fun channelsSeen(netType: String, sinceMs: Long): List<Int>
}

/**
 * A cell bar that works on every phone: it keeps the bands of the cell out of the allowed channels
 * of the SIM (the Android system selection channels). The modem then does not camp on any cell of
 * those bands. It is coarser than an OEM bar of one cell: all cells of the band are avoided, so
 * the phone loses that band while the hold lasts. A hold has no end time: it lasts until
 * [unbar], which the caller calls when the user removes the untrusted mark.
 *
 * Rules:
 * - A hold only starts when the cell history knows a cell of another band of the same network type
 *   (seen in the last [HISTORY_MS]), and the new list keeps at least one band. Otherwise the phone
 *   could lose the network, and the hold is refused.
 * - The channels from before the first hold are kept in the memory file before anything is
 *   written. They go back when the last hold ends at [unbar]. They are not put back when the phone
 *   has other channels than the ones the app set: someone else changed them, and the app does not
 *   overwrite that.
 * - After an app or phone restart ([restoreAll]) the stored holds are put in force again.
 * - Each SIM has its own session. Cells that are held at the same time (for example a suspect
 *   cell and a cell of a modem crash) share it: the held bands add up.
 * - A change is read back. A read that differs is uncertain, and the caller reverts.
 * - The bar causes cell reselection, so the action that uses it declares a signalling cost. An end
 *   of a hold is a revert and never waits.
 *
 * @param port The system selection channels.
 * @param memory The session file.
 * @param history The cell history, for the guard.
 * @param locator The channel and the cell ID of a cell key, from the cell history.
 * @param wallMs The wall-clock time in milliseconds.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class SelectionCellBarPort(
    private val port: SelectionChannelsPort,
    private val memory: ActionMemoryStore<SelectionMemory>,
    private val history: CellHistory,
    private val locator: suspend (String) -> BarCell?,
    private val wallMs: () -> Long = System::currentTimeMillis,
) : CellBarPort {
    private val mutex = Mutex()

    override suspend fun locate(cellKey: String): BarCell? = locator(cellKey)

    override suspend fun bar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult {
        val slot = slotOf(sim) ?: return BarResult.Refused(NOT_A_SIM)
        val ran = BandSelection.ranOf(cell.netType) ?: return BarResult.Refused(NO_BAND_TABLE)
        val bands = ChannelBands.bandsOf(cell.netType, cell.arfcn)
        if (bands.isEmpty()) return BarResult.Refused(BAND_UNKNOWN)
        return mutex.withLock {
            val now = wallMs()
            // A memory that cannot be read counts as empty: the bar still applies, and the channels
            // from before it are not saved.
            val loaded = memory.load()
            val stored = loaded ?: SelectionMemory()
            val current = when (val read = port.read(slot)) {
                is SelectionReading.Specs -> read.specs
                is SelectionReading.Unavailable -> return@withLock BarResult.Refused(read.reason)
            }
            val session = stored.of(slot)
            val base = baseOf(session, current)
            val key = BandSelection.keyOf(cell.netType, cell.arfcn, cell.pci)
            val hold = SelectionHold(key, ran, bands.sorted())
            val holds = session?.holds.orEmpty().filter { it.key != key } + hold
            val away = holds.filter { it.ran == ran }.flatMapTo(HashSet()) { it.bands }
            if (!otherBandKnown(cell, away, now)) return@withLock BarResult.Refused(NO_OTHER_BAND)
            val applied = BandSelection.apply(base, holds) ?: return@withLock BarResult.Refused(NO_BAND_LEFT)
            val next = SelectionSession(slot, base.map(StoredSpec::of), applied.map(StoredSpec::of), holds)
            // When the memory cannot be written, the bar still runs and the result says so.
            val saved = memory.save(stored.with(next)) && loaded != null
            val result = put(slot, current, applied)
            when (result) {
                is Put.Done -> {
                    if (saved) BarResult.Done else BarResult.DoneOldNotSaved
                }
                is Put.Rejected -> {
                    // Nothing was written: the memory goes back to what it was.
                    memory.save(if (session == null) stored.without(slot) else stored)
                    BarResult.Failed(result.reason)
                }
                // The session stays in the memory, so an end of the hold puts the base back.
                is Put.Unsure -> BarResult.Uncertain(result.reason)
            }
        }
    }

    override suspend fun unbar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult {
        val slot = slotOf(sim) ?: return BarResult.Refused(NOT_A_SIM)
        val key = BandSelection.keyOf(cell.netType, cell.arfcn, cell.pci)
        return mutex.withLock {
            // A memory that cannot be read holds no session: there is no hold to end.
            val stored = memory.load() ?: SelectionMemory()
            val session = stored.of(slot) ?: return@withLock BarResult.Done
            if (session.holds.none { it.key == key }) return@withLock BarResult.Done
            reconcile(stored, session, session.holds.filter { it.key != key })
        }
    }

    /** True while the session of [sim] holds [cell]. */
    suspend fun holds(sim: SimSlot, cell: BarCell): Boolean {
        val slot = slotOf(sim) ?: return false
        val key = BandSelection.keyOf(cell.netType, cell.arfcn, cell.pci)
        return mutex.withLock { memory.load()?.of(slot)?.holds.orEmpty().any { it.key == key } }
    }

    /**
     * Puts the stored holds in force again. The app calls it at its start. A hold ends only at
     * [unbar]: the action that owns it calls that when the user removes the untrusted mark, also
     * after a restart.
     */
    suspend fun restoreAll() {
        mutex.withLock {
            val stored = memory.load() ?: return@withLock
            for (session in stored.sessions) {
                val latest = memory.load() ?: return@withLock
                val current = latest.of(session.slot) ?: continue
                val result = reconcile(latest, current, current.holds)
                if (result !is BarResult.Done) NjLog.w(TAG, "The hold of slot ${session.slot} is not settled: $result")
            }
        }
    }

    /**
     * Sets the channels of [session] for [holds] (the holds that stay). With no hold left, the base
     * goes back, only when the phone still has the channels that the app set. The caller holds the mutex.
     */
    @Suppress("ReturnCount")
    private suspend fun reconcile(
        stored: SelectionMemory,
        session: SelectionSession,
        holds: List<SelectionHold>,
    ): BarResult {
        val slot = session.slot
        val current = when (val read = port.read(slot)) {
            is SelectionReading.Specs -> read.specs
            is SelectionReading.Unavailable -> return BarResult.Failed(read.reason)
        }
        val applied = session.applied.mapNotNull(StoredSpec::toSpec)
        val base = baseOf(session, current)
        if (holds.isEmpty()) {
            if (SelectionSpec.normalized(current) == SelectionSpec.normalized(applied)) {
                when (val result = put(slot, current, base)) {
                    is Put.Done -> Unit
                    is Put.Rejected -> return BarResult.Failed(result.reason)
                    is Put.Unsure -> return BarResult.Uncertain(result.reason)
                }
            }
            // The channels are back. A memory that cannot be written is no error.
            if (!memory.save(stored.without(slot))) NjLog.w(TAG, "The cell bar memory cannot be written after the unbar.")
            return BarResult.Done
        }
        val next = BandSelection.apply(base, holds) ?: return BarResult.Failed(NO_BAND_LEFT)
        val updated = SelectionSession(slot, base.map(StoredSpec::of), next.map(StoredSpec::of), holds)
        if (!memory.save(stored.with(updated))) NjLog.w(TAG, "The cell bar memory cannot be written before the change.")
        when (val result = put(slot, current, next)) {
            is Put.Done -> Unit
            is Put.Rejected -> return BarResult.Failed(result.reason)
            is Put.Unsure -> return BarResult.Uncertain(result.reason)
        }
        return BarResult.Done
    }

    /**
     * The channels from before the first hold. When the phone has other channels than the session
     * set, someone changed them, and they are the new base.
     */
    private fun baseOf(session: SelectionSession?, current: List<SelectionSpec>): List<SelectionSpec> {
        if (session == null) return current
        val applied = session.applied.mapNotNull(StoredSpec::toSpec)
        return if (SelectionSpec.normalized(current) == SelectionSpec.normalized(applied)) {
            session.base.mapNotNull(StoredSpec::toSpec)
        } else {
            current
        }
    }

    private sealed interface Put {
        data object Done : Put
        data class Rejected(val reason: String) : Put
        data class Unsure(val reason: String) : Put
    }

    /** Writes [next] unless the phone has it already, then reads it back. */
    private suspend fun put(slot: Int, current: List<SelectionSpec>, next: List<SelectionSpec>): Put {
        if (SelectionSpec.normalized(current) == SelectionSpec.normalized(next)) return Put.Done
        when (val written = port.write(slot, next)) {
            SelectionWriting.Done -> Unit
            is SelectionWriting.NotWritten -> return Put.Rejected(written.reason)
            is SelectionWriting.Uncertain -> return Put.Unsure(written.reason)
        }
        return when (val back = port.read(slot)) {
            is SelectionReading.Specs ->
                if (SelectionSpec.normalized(back.specs) == SelectionSpec.normalized(next)) {
                    Put.Done
                } else {
                    Put.Unsure(READ_BACK_MISMATCH)
                }
            is SelectionReading.Unavailable -> Put.Unsure(READ_BACK_FAILED)
        }
    }

    /** True when the history has a channel of another band of the cell network type. */
    private suspend fun otherBandKnown(cell: BarCell, away: Set<Int>, now: Long): Boolean {
        val seen = try {
            history.channelsSeen(cell.netType, now - HISTORY_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The cell history cannot be read (${e::class.java.simpleName}).")
            return false
        }
        return seen.any { channel ->
            val bands = ChannelBands.bandsOf(cell.netType, channel)
            bands.isNotEmpty() && bands.none { it in away }
        }
    }

    private fun slotOf(sim: SimSlot): Int? = sim.index.takeIf { !sim.isDevice && it in 0..MAX_SLOT }

    companion object {
        private const val TAG = "NjSelectionBar"
        private const val MAX_SLOT = 3

        /** The history that the guard reads: a day. */
        const val HISTORY_MS: Long = 24L * 60L * 60L * 1_000L

        const val NOT_A_SIM: String = "not_a_sim_slot"
        const val NO_BAND_TABLE: String = "no_band_table"
        const val BAND_UNKNOWN: String = "band_unknown"
        const val NO_OTHER_BAND: String = "no_other_band_known"
        const val NO_BAND_LEFT: String = "no_band_left"
        const val READ_BACK_MISMATCH: String = "read_back_mismatch"
        const val READ_BACK_FAILED: String = "read_back_failed"
    }
}
