package dev.nightjar.mast.hook.plugins.oplus.subsys

import dev.nightjar.mast.hook.payload.ipc.HookCommandHandler
import dev.nightjar.mast.hook.payload.ipc.HookCommandRegistry
import dev.nightjar.mast.hook.payload.ipc.HookCommandReply
import dev.nightjar.mast.hook.payload.ipc.HookCommandStatus
import java.nio.ByteBuffer

/** The answer of the subsys service to one call, as the hook sees it. */
sealed interface SubsysCallResult {
    /**
     * The service answered. [resultCode] 0 is success. A read also gives [value] (the scene state
     * of `getSceneMode`), or null when the answer held none.
     */
    data class Answered(val resultCode: Int, val value: Int? = null) : SubsysCallResult

    /** The call did not reach the service: [reason] says why. Nothing changed. */
    data class NotSent(val reason: String) : SubsysCallResult

    /** The call reached the service, but no answer came back in time, or the call failed after the send. */
    data class Failed(val detail: String) : SubsysCallResult
}

/** Calls one method of the subsys service. The plug-in gives the real one; tests use a fake. */
fun interface SubsysRadioCaller {
    /** Runs [command] and waits for the answer. Never throws. */
    fun call(command: SubsysRadioCommand): SubsysCallResult
}

/**
 * The subsys command of the hook in `com.oplus.subsys`: one call of an allow-listed
 * `RadioService` method ([SubsysMethod]), with the payload of [SubsysRadioWire].
 *
 * Paths: the forward path runs the bar, lock, scene and read methods. The revert path (the kind
 * with the revert flag) runs only the methods that remove a bar or a lock, a scene exit (mode 0)
 * and reads: it can never add a restriction.
 *
 * Answers:
 * - The service answered: OK, with the result code as a 4-byte big-endian integer. A read that
 *   gave a value adds the value as a second 4-byte big-endian integer (8 bytes in all).
 * - The call did not reach the service: UNSUPPORTED, with the reason as UTF-8 text.
 * - The call may have reached the service: FAILED, with the detail as UTF-8 text.
 * - A payload that is not valid, a method that is not on the allow-list, or a method on the wrong path: INVALID,
 *   with the reason as UTF-8 text. Nothing runs.
 */
object SubsysCommandHandler {
    /** The command kind. */
    const val KIND_SUBSYS_RADIO: Int = 1002

    /** The reason text of a method on the wrong path. */
    const val REASON_WRONG_PATH: String = "wrong_path"

    /** Registers the command with [registry]. */
    fun register(registry: HookCommandRegistry, caller: () -> SubsysRadioCaller): Boolean = registry.register(
        KIND_SUBSYS_RADIO,
        revert = HookCommandHandler { payload -> run(payload, caller(), revert = true) },
        handler = HookCommandHandler { payload -> run(payload, caller(), revert = false) },
    )

    /** Decodes [payload] and runs it on [caller]. [revert] is true on the revert path. Never throws. */
    fun run(payload: ByteArray, caller: SubsysRadioCaller, revert: Boolean): HookCommandReply {
        val command = when (val decoded = SubsysRadioWire.decode(payload)) {
            is SubsysDecode.Valid -> decoded.command
            is SubsysDecode.Invalid -> return invalid(decoded.reason)
        }
        val pathAllowed = if (revert) command.method.runsOnRevertPath(command.args) else command.method.runsOnForwardPath()
        if (!pathAllowed) return invalid(REASON_WRONG_PATH)
        val result = try {
            caller.call(command)
        } catch (e: Exception) {
            // The caller should not throw. If it does, the call may have been sent.
            SubsysCallResult.Failed("caller_error")
        }
        return when (result) {
            is SubsysCallResult.Answered -> {
                val value = result.value
                val bytes = if (value == null) {
                    ByteBuffer.allocate(Int.SIZE_BYTES).putInt(result.resultCode)
                } else {
                    ByteBuffer.allocate(2 * Int.SIZE_BYTES).putInt(result.resultCode).putInt(value)
                }
                HookCommandReply.ok(bytes.array())
            }
            is SubsysCallResult.NotSent -> HookCommandReply(HookCommandStatus.UNSUPPORTED, text(result.reason))
            is SubsysCallResult.Failed -> HookCommandReply(HookCommandStatus.FAILED, text(result.detail))
        }
    }

    private fun invalid(reason: String) = HookCommandReply(HookCommandStatus.INVALID, text(reason))

    // Reasons are short fixed words; the bound keeps a long text from an exception out of the answer.
    private fun text(value: String): ByteArray = value.take(MAX_TEXT_CHARS).toByteArray(Charsets.UTF_8)

    private const val MAX_TEXT_CHARS = 64
}
