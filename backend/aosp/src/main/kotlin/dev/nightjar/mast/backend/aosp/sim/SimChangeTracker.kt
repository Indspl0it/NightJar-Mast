package dev.nightjar.mast.backend.aosp.sim

import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.SimChanged

/**
 * The identity of the card in one slot, without the raw ICCID. Each identity field is null when
 * the framework did not give it.
 */
internal data class SlotIdentity(
    val slot: Int,
    val presence: CardPresence,
    val subscriptionId: Int?,
    val iccidHash: IdHash?,
    val esim: Boolean,
    val homePlmn: Plmn?,
)

/** One detected change. [iccidHash] is the hash of the card that the change is about. */
internal data class SimChange(
    val slot: Int,
    val change: SimChanged.Change,
    val iccidHash: IdHash?,
    val esim: Boolean,
)

/**
 * Compares each new set of slot identities with the last known one and names the changes.
 *
 * Rules:
 * - The tracker starts from the identities saved by the last run ([seed]), so a swap or removal
 *   while the app or the phone was off is found on the first read. A slot with no saved identity
 *   takes its first definite reading as its baseline and gives no change.
 * - An unknown slot keeps its last known state and gives no change.
 * - A slot that is missing from a reading keeps its state, because a missing slot can be a
 *   transient framework answer. It is forgotten, without a change, only when a multi-SIM
 *   configuration change confirms a slot count that leaves it out. When it comes back, its next
 *   reading is a new baseline.
 * - Two present cards are the same card unless a pair of known values differ: the ICCID hashes
 *   when both are known, else the subscription ids, else the home networks. A new subscription id
 *   in the same slot means a new card, because the framework keeps one id per ICCID.
 * - Same card: the stored identity keeps the values the new reading lacks, so a hasher that fails
 *   once does not hide a later swap.
 * - A switch between two eSIM profiles gives "profile disabled" for the old one and then
 *   "profile enabled" for the new one. Any other swap gives "ICCID changed".
 *
 * Not thread-safe. The collector calls it from one coroutine.
 */
internal class SimChangeTracker {
    private val known = mutableMapOf<Int, SlotIdentity>()

    /**
     * Starts from the identities a previous run saved. Call it before the first [update]. Negative
     * slots are ignored, and a hash that is not 16 bytes is dropped.
     */
    fun seed(stored: Map<Int, StoredIdentity>) {
        for ((slot, identity) in stored) {
            if (slot < 0) continue
            known[slot] = SlotIdentity(
                slot = slot,
                presence = if (identity.present) CardPresence.PRESENT else CardPresence.ABSENT,
                subscriptionId = identity.subscriptionId,
                iccidHash = identity.iccidHash?.takeIf { it.value_.size == ID_HASH_BYTES },
                esim = identity.esim,
                homePlmn = identity.homePlmn,
            )
        }
    }

    /**
     * The changes from the last known state to [observed]. Duplicate slots: the first one counts.
     * [confirmedSlotCount] is the slot count from the last multi-SIM configuration change, or null.
     */
    fun update(observed: List<SlotIdentity>, confirmedSlotCount: Int? = null): List<SimChange> {
        val bySlot = LinkedHashMap<Int, SlotIdentity>()
        for (identity in observed) {
            if (identity.slot >= 0 && identity.slot !in bySlot) bySlot[identity.slot] = identity
        }
        if (confirmedSlotCount != null) {
            known.keys.removeAll { it !in bySlot && it >= confirmedSlotCount }
        }
        val changes = mutableListOf<SimChange>()
        for (slot in bySlot.keys.sorted()) {
            val now = bySlot.getValue(slot)
            if (now.presence == CardPresence.UNKNOWN) continue
            val before = known[slot]
            if (before == null) {
                known[slot] = now
                continue
            }
            changes += changesBetween(before, now)
            known[slot] = if (isSameCard(before, now)) merged(before, now) else now
        }
        return changes
    }

    /** The last known state of every slot, for [SimIdentityStore.save]. Never holds the raw ICCID. */
    fun stored(): Map<Int, StoredIdentity> = known.values.associate { identity ->
        val present = identity.presence == CardPresence.PRESENT
        identity.slot to StoredIdentity(
            present = present,
            iccidHash = if (present) identity.iccidHash else null,
            subscriptionId = if (present) identity.subscriptionId else null,
            esim = present && identity.esim,
            homePlmn = if (present) identity.homePlmn else null,
        )
    }

    /**
     * The last known state of every slot, ordered by slot. Slots never seen in a definite state
     * are left out. Slots kept while missing from the readings stay in.
     */
    fun snapshot(): List<SimInfo> = known.values
        .sortedBy { it.slot }
        .map { identity ->
            val present = identity.presence == CardPresence.PRESENT
            SimInfo(
                slot = SimSlot(identity.slot),
                present = present,
                iccidHash = if (present) identity.iccidHash else null,
                imsiHash = null,
                esim = present && identity.esim,
            )
        }

    private fun changesBetween(before: SlotIdentity, now: SlotIdentity): List<SimChange> {
        val wasPresent = before.presence == CardPresence.PRESENT
        val isPresent = now.presence == CardPresence.PRESENT
        return when {
            !wasPresent && !isPresent -> emptyList()
            !wasPresent -> listOf(
                now.toChange(if (now.esim) Change.CHANGE_ESIM_PROFILE_ENABLED else Change.CHANGE_INSERTED),
            )
            !isPresent -> listOf(
                before.toChange(if (before.esim) Change.CHANGE_ESIM_PROFILE_DISABLED else Change.CHANGE_REMOVED),
            )
            isSameCard(before, now) -> emptyList()
            before.esim && now.esim -> listOf(
                before.toChange(Change.CHANGE_ESIM_PROFILE_DISABLED),
                now.toChange(Change.CHANGE_ESIM_PROFILE_ENABLED),
            )
            else -> listOf(now.toChange(Change.CHANGE_ICCID_CHANGED))
        }
    }

    private fun isSameCard(before: SlotIdentity, now: SlotIdentity): Boolean {
        if (before.presence != now.presence) return false
        if (before.presence != CardPresence.PRESENT) return true
        return when {
            before.iccidHash != null && now.iccidHash != null -> before.iccidHash == now.iccidHash
            before.subscriptionId != null && now.subscriptionId != null &&
                before.subscriptionId != now.subscriptionId -> false
            before.homePlmn != null && now.homePlmn != null && before.homePlmn != now.homePlmn -> false
            else -> true
        }
    }

    private fun merged(before: SlotIdentity, now: SlotIdentity): SlotIdentity = now.copy(
        subscriptionId = now.subscriptionId ?: before.subscriptionId,
        iccidHash = now.iccidHash ?: before.iccidHash,
        homePlmn = now.homePlmn ?: before.homePlmn,
    )

    private fun SlotIdentity.toChange(change: Change): SimChange =
        SimChange(slot = slot, change = change, iccidHash = iccidHash, esim = esim)
}

private typealias Change = SimChanged.Change

/** Size of an [IdHash] value. */
private const val ID_HASH_BYTES = 16
