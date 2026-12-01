package dev.nightjar.mast.oem.oplus.fakebs

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.io.IOException
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.NetType

/**
 * One stored event of the type "fake base station blocked", as the store keeps it.
 *
 * @property id the event row ID.
 * @property tsMs the event time, in UTC epoch milliseconds.
 * @property simSlot the SIM slot index, or null when the event names no SIM.
 * @property payload the serialized [FakeBsBlocked] body.
 */
class StoredFakeBsEvent(val id: Long, val tsMs: Long, val simSlot: Int?, val payload: ByteArray)

/**
 * Reads the stored "fake base station blocked" events, newest first. The app shell connects it to
 * the event store. It only reads.
 */
fun interface FakeBsEventSource {
    /** At most [limit] events, newest first. */
    suspend fun newest(limit: Int): List<StoredFakeBsEvent>
}

/** Whether new entries can arrive: the OEM events need the LSPosed module. */
enum class LiveEntries {
    /** The LSPosed module is active, so new blocked towers are added. */
    AVAILABLE,

    /** The LSPosed module is not active. The list shows only the stored history. */
    NEEDS_LSPOSED,

    /** The state of the LSPosed module is not known. It is shown like [NEEDS_LSPOSED]. */
    UNKNOWN,
}

/** Tells whether the LSPosed module is active: true, false or null when not known. */
fun interface HookStatus {
    fun lsposedActive(): Boolean?
}

/** What the phone did with the tower. The OEM event reports a block only. */
enum class FakeBsAction { BLOCKED_BY_PHONE }

/**
 * One entry of the blocked tower list.
 *
 * @property sim the SIM slot, or null when the event names no SIM.
 * @property cellKey the canonical cell key, or null when the event has no complete cell identity.
 * @property netType the network type, or null when not known.
 * @property arfcn the channel number, or null when not known.
 * @property bsic the 2G base station identity code, or null when not known.
 * @property pci the physical cell identity from the cell of the event, or null when not known.
 */
data class FakeBsEntry(
    val eventId: Long,
    val atMs: Long,
    val sim: SimSlot?,
    val netType: NetType?,
    val cellKey: String?,
    val arfcn: Int?,
    val bsic: Int?,
    val action: FakeBsAction,
    val pci: Int? = null,
)

/**
 * The list for the screen.
 *
 * @property entries newest first.
 * @property live whether new entries can arrive. Anything but [LiveEntries.AVAILABLE] shows the
 *   note "Needs LSPosed for new entries", and the stored history still shows.
 * @property unreadable stored events whose body could not be read. They are left out and counted.
 * @property truncated true when more events may exist than the limit allowed.
 */
data class FakeBsListState(
    val entries: List<FakeBsEntry>,
    val live: LiveEntries,
    val unreadable: Int,
    val truncated: Boolean,
) {
    /** True when the screen must show the note about the LSPosed module. */
    val showsLsposedNote: Boolean get() = live != LiveEntries.AVAILABLE
}

/**
 * The history of fake base stations that the phone blocked, from NightJar's own stored events.
 * The OEM hides this history in its settings. This class only reads: it changes no
 * setting, no modem state and no stored data.
 */
class FakeBsHistory(private val source: FakeBsEventSource, private val hook: HookStatus) {

    /** The list, newest first, with at most [limit] entries (from 1 to [MAX_ENTRIES]). */
    suspend fun list(limit: Int = DEFAULT_ENTRIES): FakeBsListState {
        val bounded = limit.coerceIn(1, MAX_ENTRIES)
        val live = when (hook.lsposedActive()) {
            true -> LiveEntries.AVAILABLE
            false -> LiveEntries.NEEDS_LSPOSED
            null -> LiveEntries.UNKNOWN
        }
        // One more than the limit tells whether more events exist.
        val events = source.newest(bounded + 1)
        var unreadable = 0
        val entries = ArrayList<FakeBsEntry>()
        for (event in events.distinctBy { it.id }) {
            val entry = toEntry(event)
            if (entry == null) unreadable++ else entries += entry
        }
        val sorted = entries.sortedWith(compareByDescending<FakeBsEntry> { it.atMs }.thenByDescending { it.eventId })
        return FakeBsListState(
            entries = sorted.take(bounded),
            live = live,
            unreadable = unreadable,
            truncated = events.size > bounded,
        )
    }

    companion object {
        const val DEFAULT_ENTRIES: Int = 200
        const val MAX_ENTRIES: Int = 1_000
        private const val MAX_PAYLOAD_BYTES: Int = 4_096

        /** The entry of [event], or null when its body cannot be read or its time is not valid. */
        internal fun toEntry(event: StoredFakeBsEvent): FakeBsEntry? {
            if (event.tsMs < 0 || event.payload.size > MAX_PAYLOAD_BYTES) return null
            val body = try {
                FakeBsBlocked.ADAPTER.decode(event.payload)
            } catch (e: IOException) {
                return null
            } catch (e: IllegalArgumentException) {
                return null
            } catch (e: IllegalStateException) {
                return null
            }
            // A stored slot that is not a valid SIM slot names no SIM. The SimSlot rules are checked
            // inside the try, so a stricter rule later never makes this throw.
            val sim = try {
                event.simSlot?.takeIf { it >= 0 }?.let(::SimSlot)
            } catch (_: IllegalArgumentException) {
                null
            }
            val netType = body.net_type.takeIf { it != NetType.NET_TYPE_UNSPECIFIED }
            val cellKey = body.cell?.let(CellKeys::fromProto)
            return FakeBsEntry(
                eventId = event.id,
                atMs = event.tsMs,
                sim = sim,
                netType = netType,
                cellKey = cellKey,
                arfcn = body.arfcn.takeIf { it > 0 },
                bsic = body.bsic?.takeIf { it in 0..BSIC_MAX },
                action = FakeBsAction.BLOCKED_BY_PHONE,
                pci = body.cell?.pci?.takeIf { it >= 0 },
            )
        }

        private const val BSIC_MAX = 63
    }
}
