package dev.nightjar.mast.enforcement.actions.radio_kill_switch

import kotlinx.serialization.Serializable

/**
 * What the radio kill switch knows before one of its changes, so that a revert can put it back.
 *
 * @property txn The journal transaction of the change, in its text form.
 * @property airplaneOn The airplane mode before the change.
 * @property stock The stored stock airplane mode before the change, or null when NightJar held
 *   nothing then.
 */
@Serializable
data class KillSwitchSnapshot(
    val txn: String,
    val airplaneOn: Boolean,
    val stock: Boolean? = null,
)

/**
 * What the radio kill switch remembers.
 *
 * @property stock The airplane mode before NightJar first turned it on. Turning the switch off puts
 *   it back. Null while NightJar holds nothing.
 * @property snapshots The newest snapshots, oldest first, at most [MAX_SNAPSHOTS].
 */
@Serializable
data class KillSwitchMemory(
    val stock: Boolean? = null,
    val snapshots: List<KillSwitchSnapshot> = emptyList(),
) {
    /** The snapshot of the transaction [txn], or null when it is not stored. */
    fun snapshot(txn: String): KillSwitchSnapshot? = snapshots.lastOrNull { it.txn == txn }

    /** This memory with [snapshot] added and the new [stock]. */
    fun with(snapshot: KillSwitchSnapshot, stock: Boolean?): KillSwitchMemory = KillSwitchMemory(
        stock = stock,
        snapshots = (snapshots.filter { it.txn != snapshot.txn } + snapshot).takeLast(MAX_SNAPSHOTS),
    )

    companion object {
        /** The most transactions that a revert can still undo. */
        const val MAX_SNAPSHOTS: Int = 32
    }
}
