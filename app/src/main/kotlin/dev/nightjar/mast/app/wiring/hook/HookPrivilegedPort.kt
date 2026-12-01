package dev.nightjar.mast.app.wiring.hook

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookAllow2gPort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookOutcome
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookTogglePort
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.hook.host.HookCommandResult
import dev.nightjar.mast.hook.host.HookHost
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

    private suspend fun send(kind: Int, payload: ByteArray, revert: Boolean): HookOutcome {
        val sessionId = port.processes.value.firstOrNull { it.processName == HookHubLink.PHONE_PROCESS }?.sessionId
            ?: return HookOutcome.NotHandled(REASON_NO_HOOK)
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
            HookCommandResult.FAILED -> HookOutcome.Uncertain(firstText(result, "failed"))
            HookCommandResult.TIMEOUT -> HookOutcome.Uncertain("timeout")
            HookCommandResult.CONNECTION_LOST -> HookOutcome.Uncertain("connection_lost")
            else -> HookOutcome.Uncertain("unknown_status")
        }

        private val WORD = Regex("[a-z_]{1,64}")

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
