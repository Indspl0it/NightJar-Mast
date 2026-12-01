package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The lock of each setting. One setting has one writer at a time: a forward change from the
 * [EnforcementRuntime] and a revert from the journal reverter share the lock of their setting, so
 * a restore never runs in the middle of a change and a change never lands after the restore of
 * its setting read the value. Other settings keep running.
 *
 * A setting that an action changes for the whole device ([DeviceWideAction]) uses the lock of the
 * device target, whatever SIM the call names.
 *
 * The lock does not nest: code that holds it must not call another holder of the same lock.
 */
@Singleton
class TargetLocks @Inject constructor() {
    private val locks = ConcurrentHashMap<Target, Mutex>()

    /** The lock of the setting that [action] changes at [target]. */
    internal fun mutexFor(action: ActionPlugin, target: Target): Mutex =
        locks.getOrPut(lockTargetOf(action, target)) { Mutex() }

    /** Runs [block] while it holds the lock of the setting that [action] changes at [target]. */
    suspend fun <T> withLock(action: ActionPlugin, target: Target, block: suspend () -> T): T =
        mutexFor(action, target).withLock { block() }

    internal companion object {
        /** The target whose lock [action] uses: the device target for a [DeviceWideAction], else [target]. */
        fun lockTargetOf(action: ActionPlugin, target: Target): Target =
            if (action is DeviceWideAction) Target(target.featureId, SimSlot.DEVICE) else target
    }
}
