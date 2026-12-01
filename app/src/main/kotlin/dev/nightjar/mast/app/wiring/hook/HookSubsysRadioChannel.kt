package dev.nightjar.mast.app.wiring.hook

import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.hook.host.HookCommandResult
import dev.nightjar.mast.hook.host.HookHub
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysCommandHandler
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysMethod
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysRadioCommand
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysRadioWire
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.ril.HookAnswerStatus
import dev.nightjar.mast.oem.oplus.ril.MethodCheck
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioAllowList
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioChannel
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioCodec
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioReply
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioRequest
import kotlinx.coroutines.flow.StateFlow

/** The parts of the hook hub that the subsys channel uses. Tests use a fake. */
interface SubsysCommandPort {
    /** The registered hooked processes. */
    val processes: StateFlow<List<HookProcessInfo>>

    /** Runs one command in the hooked process of [sessionId]. See [HookHub.runCommandOnSession]. */
    suspend fun runCommand(sessionId: Long, kind: Int, payload: ByteArray, timeoutMs: Long, revert: Boolean): HookCommandResult
}

/** [SubsysCommandPort] on the process-wide [HookHub]. */
class HubSubsysCommandPort(private val hub: HookHub) : SubsysCommandPort {
    override val processes: StateFlow<List<HookProcessInfo>> get() = hub.processes

    override suspend fun runCommand(sessionId: Long, kind: Int, payload: ByteArray, timeoutMs: Long, revert: Boolean): HookCommandResult =
        hub.runCommandOnSession(sessionId, kind, payload, timeoutMs, revert)
}

/**
 * The [SubsysRadioChannel] of the app: it sends each request as the subsys command of the hook in
 * `com.oplus.subsys` ([SubsysCommandHandler]) and turns the answer into a [SubsysRadioReply].
 *
 * Before the send it checks the method name against the app's allow-list again, finds the
 * hooked subsystem process by its process name, and builds the hook command. A request that
 * fails a check is [SubsysRadioReply.NotSent]. A revert method goes on the revert path of the
 * command.
 *
 * Answer to reply:
 * - OK with a 4-byte result code: [SubsysRadioReply.Answered]. OK with 8 bytes (a read): the
 *   result code and the read value.
 * - Unsupported, invalid, busy, not registered, not sent, too many
 *   pending: [SubsysRadioReply.NotSent]. Nothing ran.
 * - Failed, timeout, connection lost, an OK without a 4-byte result, or an unknown status:
 *   [SubsysRadioReply.Failed]. The call may have reached the modem.
 *
 * The hub keys each hooked process by its own session, so the subsystem process works next to the
 * system server although both share the system UID.
 *
 * A request goes out at once. It does not wait for a call.
 *
 * @param port The hook hub.
 * @param timeoutMs The longest wait for the hook's answer. Above the hook's own wait for the service.
 */
class HookSubsysRadioChannel(
    private val port: SubsysCommandPort,
    private val subsysProcess: () -> String?,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : SubsysRadioChannel {

    override suspend fun call(request: SubsysRadioRequest): SubsysRadioReply {
        val allowed = SubsysRadioAllowList.check(request.methodName) as? MethodCheck.Allowed
            ?: return SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_NOT_ALLOWED)
        val method = SubsysMethod.byName(allowed.method.methodName) ?: return SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_NOT_ALLOWED)
        val slot = SubsysRadioRequest.SERVICES.indexOf(request.service)
        val command = try {
            SubsysRadioCommand(method, slot, request.txn.value, SubsysRadioCodec.argumentsOf(request.args))
        } catch (e: IllegalArgumentException) {
            return SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_INVALID)
        }
        // The process name is profile data. A profile with no name means no hook runs: nothing is sent.
        val process = subsysProcess() ?: return SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_NO_HOOK)
        val sessionId = port.processes.value.firstOrNull { it.processName == process }?.sessionId
            ?: return SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_NO_HOOK)
        // A revert, a scene exit and a read go on the revert path: they never add a restriction.
        val revert = request.args.isRevert || method.isRead
        val result = port.runCommand(
            sessionId = sessionId,
            kind = SubsysCommandHandler.KIND_SUBSYS_RADIO,
            payload = SubsysRadioWire.encode(command),
            timeoutMs = timeoutMs,
            revert = revert,
        )
        return replyOf(result)
    }

    companion object {
        /** The id of the hook plug-in whose profile items name the subsystem process. */
        const val HOOK_ID: String = OplusExtension.SUBSYS_RADIO_HOOK

        /** The profile item (`process=<name>`) with the process of the subsystem service. */
        const val PROCESS_ITEM: String = "process"

        /**
         * The process of the subsystem service, from the `process` item of the hook entry of
         * [profile] (the same item that the build copies into the hook scope data), or null when
         * the profile names none. The first name wins.
         */
        fun processOf(profile: DeviceProfile?): String? = processIn(HookProfileParams.of(profile))

        /** The subsystem process in the hook [params] of a profile ([HookProfileParams]), or null. */
        internal fun processIn(params: Map<String, Map<String, String>>): String? =
            params[HOOK_ID]?.get(PROCESS_ITEM)?.substringBefore('|')?.trim()?.takeIf { it.isNotEmpty() }

        /** The wait for the hook's answer. The primitives wait 10 s, the hook waits 6 s for the service. */
        const val DEFAULT_TIMEOUT_MS: Long = 8_000L

        /** The reply for the hook answer [result]: the hook status goes to the OPLUS codec. */
        fun replyOf(result: HookCommandResult): SubsysRadioReply = SubsysRadioCodec.replyOf(statusOf(result.status), result.result)

        private fun statusOf(status: Int): HookAnswerStatus = when (status) {
            HookCommandResult.OK -> HookAnswerStatus.OK
            HookCommandResult.UNSUPPORTED -> HookAnswerStatus.UNSUPPORTED
            HookCommandResult.INVALID -> HookAnswerStatus.INVALID
            HookCommandResult.BUSY -> HookAnswerStatus.BUSY
            HookCommandResult.NOT_REGISTERED -> HookAnswerStatus.NOT_REGISTERED
            HookCommandResult.NOT_SENT -> HookAnswerStatus.NOT_SENT
            HookCommandResult.TOO_MANY_PENDING -> HookAnswerStatus.TOO_MANY_PENDING
            HookCommandResult.FAILED -> HookAnswerStatus.FAILED
            HookCommandResult.TIMEOUT -> HookAnswerStatus.TIMEOUT
            HookCommandResult.CONNECTION_LOST -> HookAnswerStatus.CONNECTION_LOST
            else -> HookAnswerStatus.UNKNOWN
        }
    }
}
