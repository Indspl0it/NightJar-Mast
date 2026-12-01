package dev.nightjar.mast.hook.payload.ipc

import nightjar.contract.v1.PolicySnapshot

/**
 * Receives the policy snapshots of the app in a hooked process and passes each newer one to the
 * appliers of the plug-ins.
 *
 * - A plug-in registers its applier once, from its install. There is no central list.
 * - An applier that registers after a snapshot arrived gets the current snapshot at once.
 * - A snapshot that cannot be decoded, or whose version is not higher than the current one, is
 *   ignored and counted.
 * - Appliers run under the lock, in register order, so no applier sees an older snapshot after a
 *   newer one. They must be fast (set a field) and must not throw; a throw is caught.
 */
class PolicySnapshotReceiver {
    private val lock = Any()
    private val appliers = ArrayList<(PolicySnapshot) -> Unit>()
    private var current: PolicySnapshot? = null
    private var ignored = 0L

    /** The version of the current snapshot, or 0 before the first one. */
    val version: Long get() = synchronized(lock) { current?.version ?: 0L }

    /** Snapshots that were not decodable or not newer. */
    val ignoredCount: Long get() = synchronized(lock) { ignored }

    /**
     * Adds [applier] and gives it the current snapshot, when one exists. An applier that is equal to
     * a registered one (the same function reference) is not added again.
     */
    fun register(applier: (PolicySnapshot) -> Unit) {
        synchronized(lock) {
            if (applier in appliers || appliers.size >= MAX_APPLIERS) return
            appliers += applier
            current?.let { safeApply(applier, it) }
        }
    }

    /** Decodes [bytes] and applies the snapshot when it is newer. Returns true when it was applied. */
    fun receive(bytes: ByteArray): Boolean {
        val snapshot = try {
            PolicySnapshot.ADAPTER.decode(bytes)
        } catch (_: Throwable) {
            synchronized(lock) { ignored++ }
            return false
        }
        synchronized(lock) {
            if (snapshot.version <= 0L || snapshot.version <= (current?.version ?: 0L)) {
                ignored++
                return false
            }
            current = snapshot
            for (applier in appliers) safeApply(applier, snapshot)
        }
        return true
    }

    private fun safeApply(applier: (PolicySnapshot) -> Unit, snapshot: PolicySnapshot) {
        try {
            applier(snapshot)
        } catch (_: Throwable) {
            // One faulty applier must not stop the others or reach the binder thread.
        }
    }

    private companion object {
        /** More appliers than plug-ins exist is a fault: such a register is ignored. */
        const val MAX_APPLIERS = 64
    }
}

/** The policy snapshot receiver of this process. Plug-ins call [register] from their install. */
object PolicySnapshots {
    val receiver: PolicySnapshotReceiver = PolicySnapshotReceiver()

    /** See [PolicySnapshotReceiver.register]. */
    fun register(applier: (PolicySnapshot) -> Unit) = receiver.register(applier)
}
