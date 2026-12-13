package dev.nightjar.mast.enforcement.actions.root_toggle

import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import javax.inject.Inject

/** The result of one setting write. */
sealed interface ToggleWrite {
    /** The phone service took the value. */
    data object Done : ToggleWrite

    /** Nothing changed. */
    data class NotWritten(val reason: String) : ToggleWrite

    /** The call may have run: the caller must read the setting back. */
    data class Uncertain(val reason: String) : ToggleWrite
}

/** Reads and writes the on/off telephony settings of the root binder. */
interface RootTogglePort {
    /** The value of [toggle] ([slot] for a per-subscription setting), or null when it cannot be read. */
    suspend fun read(toggle: RootToggle, slot: Int?): Boolean?

    /** Writes [enabled] to [toggle] ([slot] for a per-subscription setting). It never throws. */
    suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite

    /**
     * True when a read of [toggle] now finds the phone not ready ([PhoneReadiness]): its process
     * restarts. A port that cannot tell gives false.
     */
    suspend fun phoneNotReady(toggle: RootToggle, slot: Int?): Boolean = false
}

/** [RootTogglePort] on the root binder invoker. The app starts no shell command for it. */
class RootBinderTogglePort @Inject constructor(
    private val invoker: RootBinderInvoker,
) : RootTogglePort {
    override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? {
        val request = try {
            RootBinderRequest.GetToggle(toggle, slot)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return when (val result = invoker.call(request)) {
            is RootBinderResult.BoolValue -> result.value
            is RootBinderResult.Unavailable, is RootBinderResult.LongValue, is RootBinderResult.Specs, is RootBinderResult.Text, RootBinderResult.Done -> null
        }
    }

    override suspend fun phoneNotReady(toggle: RootToggle, slot: Int?): Boolean {
        val request = try {
            RootBinderRequest.GetToggle(toggle, slot)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return PhoneReadiness.isNotReady(invoker.call(request))
    }

    override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite {
        val request = try {
            RootBinderRequest.SetToggle(toggle, enabled, slot)
        } catch (e: IllegalArgumentException) {
            return ToggleWrite.NotWritten("Not a valid request: ${e.message}")
        }
        return when (val result = invoker.call(request)) {
            RootBinderResult.Done -> ToggleWrite.Done
            is RootBinderResult.BoolValue ->
                if (result.value) ToggleWrite.Done else ToggleWrite.NotWritten("The phone service refused the value.")
            is RootBinderResult.Unavailable ->
                if (result.mayHaveRun) ToggleWrite.Uncertain(result.reason) else ToggleWrite.NotWritten(result.reason)
            is RootBinderResult.LongValue, is RootBinderResult.Specs, is RootBinderResult.Text -> ToggleWrite.Uncertain("Unexpected result.")
        }
    }
}
