package dev.nightjar.mast.app.wiring.hook

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookAllow2gPort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookMaskRead
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookOutcome
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookTogglePort
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.hook.host.HookCommandResult
import dev.nightjar.mast.hook.host.HookHost
import dev.nightjar.mast.hook.plugins.aosp.iradio.control.PrivilegedCalls
import dev.nightjar.mast.hook.plugins.aosp.iradio.control.PrivilegedCommands
import javax.inject.Singleton

/**
 * The app side of the privileged radio policy calls of the phone process (the hook commands for
 * allow 2G, require encryption and the two transparency switches). It is the first path of those
 * features: [HookOutcome.NotHandled] sends the caller to the root binder.
 *
 * Mapping to the hook commands:
 * - The 2G call of one SIM: `setAllowed2G(slot, allowed)`. Allowing 2G again is a revert.
 * - `NULL_CIPHER_AND_INTEGRITY` is "null cipher allowed"; the hook command is "cipher required",
 *   the opposite value. Allowing null cipher again is a revert (it removes a restriction).
 * - The identifier disclosure and security algorithm update switches: switching off is the revert.
 * - N1 mode has no hook call that works: the hook answers "unsupported" for it on every phone that
 *   was tried, so the app does not send it. The 5G mode feature uses the radio HAL and the OEM service.
 *
 * Answer to outcome:
 * - OK: [HookOutcome.Applied] (the hook read the value back).
 * - Unsupported, busy, not registered, not sent, too many waiting: [HookOutcome.NotHandled]. Nothing ran.
 * - Invalid: [HookOutcome.Refused]. The root binder is not tried: a refusal must stand.
 * - Failed with the mask unchanged (the phone did not take the write): [HookOutcome.Refused] with
 *   [Enable2gReasonPort.NOT_TAKEN]. The root binder would get the same answer, so it is not tried.
 * - Failed (read-back mismatch), timeout or lost connection: [HookOutcome.Uncertain]. The caller reads back.
 *
 * A change never waits for a call.
 *
 * @param port The hook hub.
 * @param timeoutMs The longest wait for the hook's answer.
 */
class HookPrivilegedPort(
    private val port: SubsysCommandPort,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : HookTogglePort, HookAllow2gPort {

    override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): HookOutcome = when (toggle) {
        RootToggle.NULL_CIPHER_AND_INTEGRITY ->
            send(PrivilegedCommands.KIND_REQUIRE_CIPHER, byteArrayOf(flag(!enabled)), revert = enabled)
        RootToggle.CELLULAR_IDENTIFIER_DISCLOSURE ->
            send(PrivilegedCommands.KIND_IDENTIFIER_TRANSPARENCY, byteArrayOf(flag(enabled)), revert = !enabled)
        RootToggle.SECURITY_ALGORITHMS_UPDATED ->
            send(PrivilegedCommands.KIND_SECURITY_ALGORITHMS_UPDATED, byteArrayOf(flag(enabled)), revert = !enabled)
        else -> HookOutcome.NotHandled(REASON_NO_COMMAND)
    }

    override suspend fun setAllowed(slot: Int, allowed: Boolean, revert: Boolean): HookOutcome {
        if (slot !in 0..MAX_SLOT) return HookOutcome.Refused("bad_slot")
        return send(PrivilegedCommands.KIND_SET_ALLOWED_2G, byteArrayOf(slot.toByte(), flag(allowed)), revert)
    }

    override suspend fun read(slot: Int): HookMaskRead {
        if (slot !in 0..MAX_SLOT) return HookMaskRead.Failed("bad_slot")
        val sessionId = phoneSession() ?: return HookMaskRead.NotHandled(REASON_NO_HOOK)
        val result = port.runCommand(sessionId, PrivilegedCommands.KIND_READ_ALLOWED_2G, byteArrayOf(slot.toByte()), timeoutMs, false)
        return maskReadOf(result)
    }

    private fun phoneSession(): Long? =
        port.processes.value.firstOrNull { it.processName == HookHubLink.PHONE_PROCESS }?.sessionId

    private suspend fun send(kind: Int, payload: ByteArray, revert: Boolean): HookOutcome {
        val sessionId = phoneSession() ?: return HookOutcome.NotHandled(REASON_NO_HOOK)
        return outcomeOf(port.runCommand(sessionId, kind, payload, timeoutMs, revert))
    }

    companion object {
        /** The wait for the hook's answer. The hook reads the value back, so it needs a short time. */
        const val DEFAULT_TIMEOUT_MS: Long = 8_000L

        const val REASON_NO_HOOK: String = "no_phone_hook"
        const val REASON_NO_COMMAND: String = "no_hook_command"
        private const val MAX_SLOT = 7

        private fun flag(on: Boolean): Byte = if (on) 1 else 0

        /** The outcome of the hook answer [result]. */
        fun outcomeOf(result: HookCommandResult): HookOutcome = when (result.status) {
            HookCommandResult.OK -> HookOutcome.Applied
            HookCommandResult.UNSUPPORTED -> HookOutcome.NotHandled(firstText(result, "unsupported"))
            HookCommandResult.BUSY -> HookOutcome.NotHandled("busy")
            HookCommandResult.NOT_REGISTERED -> HookOutcome.NotHandled("not_registered")
            HookCommandResult.NOT_SENT -> HookOutcome.NotHandled("not_sent")
            HookCommandResult.TOO_MANY_PENDING -> HookOutcome.NotHandled("too_many_pending")
            HookCommandResult.INVALID -> HookOutcome.Refused("invalid")
            HookCommandResult.FAILED -> failedOutcome(firstText(result, "failed"))
            HookCommandResult.TIMEOUT -> HookOutcome.Uncertain("timeout")
            HookCommandResult.CONNECTION_LOST -> HookOutcome.Uncertain("connection_lost")
            else -> HookOutcome.Uncertain("unknown_status")
        }

        /**
         * A failure whose read-back still gave the prior value did not change the phone: the phone
         * process kept its mask. It is a refusal with [Enable2gReasonPort.NOT_TAKEN], so the root
         * binder does not send the same write again. Any other failure may have changed the value.
         */
        private fun failedOutcome(reason: String): HookOutcome =
            if (reason == PrivilegedCalls.NOT_TAKEN) HookOutcome.Refused(Enable2gReasonPort.NOT_TAKEN) else HookOutcome.Uncertain(reason)

        private val WORD = Regex("[a-z_]{1,64}")

        /**
         * The read answer [result]: OK carries text(subscription ID), text(mask), text(loaded). An
         * answer that does not parse, a timeout or a lost link is [HookMaskRead.NotHandled], so the
         * root binder reads instead.
         */
        fun maskReadOf(result: HookCommandResult): HookMaskRead = when (result.status) {
            HookCommandResult.OK -> {
                val parts = texts(result.result)
                val subId = parts?.getOrNull(0)?.toIntOrNull()
                val mask = parts?.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L }
                val loaded = when (parts?.getOrNull(2)) {
                    "1" -> true
                    "0" -> false
                    else -> null
                }
                if (subId == null || mask == null) HookMaskRead.NotHandled("bad_answer") else HookMaskRead.Read(mask, subId, loaded)
            }
            HookCommandResult.FAILED -> HookMaskRead.Failed(firstText(result, "failed"))
            else -> HookMaskRead.NotHandled(firstText(result, "not_handled"))
        }

        /** Every text of [bytes] (each a 2-byte length, then UTF-8), or null when the bytes do not parse. */
        private fun texts(bytes: ByteArray): List<String>? {
            val out = ArrayList<String>()
            var at = 0
            while (at < bytes.size) {
                if (bytes.size - at < 2 || out.size >= MAX_TEXTS) return null
                val size = (bytes[at].toInt() and 0xFF shl 8) or (bytes[at + 1].toInt() and 0xFF)
                at += 2
                if (size > bytes.size - at || size > MAX_TEXT_BYTES) return null
                out += String(bytes, at, size, Charsets.UTF_8)
                at += size
            }
            return out
        }

        private const val MAX_TEXTS = 8
        private const val MAX_TEXT_BYTES = 64

        /** The first text of the answer (2-byte length, then UTF-8), when it is a short fixed word; else [fallback]. */
        private fun firstText(result: HookCommandResult, fallback: String): String {
            val bytes = result.result
            if (bytes.size < 2) return fallback
            val size = (bytes[0].toInt() and 0xFF shl 8) or (bytes[1].toInt() and 0xFF)
            if (size > bytes.size - 2) return fallback
            val text = String(bytes, 2, size, Charsets.UTF_8)
            return if (WORD.matches(text)) text else fallback
        }
    }
}

/** Binds the privileged hook paths as the first path of the allow 2G and telephony toggle features. */
@Module
@InstallIn(SingletonComponent::class)
object HookPrivilegedWiringModule {
    @Provides
    @Singleton
    fun hookPrivilegedPort(): HookPrivilegedPort = HookPrivilegedPort(HubSubsysCommandPort(HookHost.hub))

    @Provides
    fun hookTogglePort(port: HookPrivilegedPort): HookTogglePort = port

    @Provides
    fun hookAllow2gPort(port: HookPrivilegedPort): HookAllow2gPort = port
}
