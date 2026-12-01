package dev.nightjar.mast.app.wiring.hook

import dev.nightjar.mast.hook.host.HookConfirmRequest
import dev.nightjar.mast.hook.host.HookHub
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.host.PolicyPushResult
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.PolicySnapshot

/**
 * The app-to-hook calls of the hook hub that the app wiring uses. Production code uses
 * [HubHookPort] on the process-wide hub. JVM tests use a fake, because the hub constructor is
 * internal to the hook module.
 */
interface HookHubPort {
    /** The registered hooked processes. */
    val processes: StateFlow<List<HookProcessInfo>>

    /** Stores the snapshot and sends it to every hooked process. */
    fun pushPolicy(snapshot: PolicySnapshot): PolicyPushResult

    /** Sets the receiver of confirmation requests. Null removes it. */
    fun setConfirmListener(listener: ((HookConfirmRequest) -> Unit)?)

    /**
     * Answers a confirmation request of the process of [sessionId] (see [HookConfirmRequest.sessionId]).
     * False when the process is gone or the call failed.
     */
    fun release(sessionId: Long, confirmId: Long, allow: Boolean): Boolean
}

/** [HookHubPort] on a real [HookHub]. */
class HubHookPort(private val hub: HookHub) : HookHubPort {
    override val processes: StateFlow<List<HookProcessInfo>> get() = hub.processes

    override fun pushPolicy(snapshot: PolicySnapshot): PolicyPushResult = hub.pushPolicy(snapshot)

    override fun setConfirmListener(listener: ((HookConfirmRequest) -> Unit)?) = hub.setConfirmListener(listener)

    override fun release(sessionId: Long, confirmId: Long, allow: Boolean): Boolean =
        hub.releaseSession(sessionId, confirmId, allow)
}
