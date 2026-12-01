package dev.nightjar.mast.backend.aosp.sim

import dev.nightjar.mast.dal.api.model.Plmn
import nightjar.contract.v1.IdHash

/**
 * The last known identity of the card in one slot, kept between app runs. It never holds the raw
 * ICCID: [iccidHash] is the keyed hash from [IccidHasher].
 */
data class StoredIdentity(
    val present: Boolean,
    val iccidHash: IdHash?,
    val subscriptionId: Int?,
    val esim: Boolean,
    val homePlmn: Plmn?,
)

/**
 * Keeps the slot identities between app runs, so that a SIM swapped while the app or the phone
 * was off is reported on the first read. The app binds it to the store. Keys are logical slot
 * indexes, counted from zero.
 *
 * Both functions may block and are called on the read dispatcher. Both may throw. When [load]
 * fails, the first read is a baseline. When [save] fails, the collector tries again after the next
 * change.
 */
interface SimIdentityStore {
    fun load(): Map<Int, StoredIdentity>

    fun save(identities: Map<Int, StoredIdentity>)
}
