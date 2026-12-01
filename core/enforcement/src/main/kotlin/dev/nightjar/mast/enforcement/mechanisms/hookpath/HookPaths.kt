package dev.nightjar.mast.enforcement.mechanisms.hookpath

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle

/**
 * What the privileged telephony hook in the phone process did with one call. The hook is the
 * first path of each call; the root binder is the second.
 */
sealed interface HookOutcome {
    /** The hook applied the value and read it back. */
    data object Applied : HookOutcome

    /**
     * Nothing ran: the hook is not registered, not reachable, busy or reports the call as unsupported.
     * The caller tries the next path.
     */
    data class NotHandled(val reason: String) : HookOutcome

    /** The hook refused the call (the arguments are not valid). The next path must not run. */
    data class Refused(val reason: String) : HookOutcome

    /** The call may have run (no answer in time, the connection ended, or the read-back did not match). The caller reads the value back. */
    data class Uncertain(val reason: String) : HookOutcome
}

/** The telephony toggles through the hook of the phone process. The app binds it when the hook module is in the build. */
interface HookTogglePort {
    /**
     * Writes [enabled] to [toggle] ([slot] for a per-subscription setting). A toggle that has no
     * hook command gives [HookOutcome.NotHandled].
     */
    suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): HookOutcome
}

/** The "allow 2G" call of one SIM through the hook of the phone process. */
interface HookAllow2gPort {
    /**
     * Allows ([allowed] true) or disallows 2G on [slot]. [revert] marks a call that puts the stock
     * value back.
     */
    suspend fun setAllowed(slot: Int, allowed: Boolean, revert: Boolean): HookOutcome
}

/**
 * [RootTogglePort] with the hook first and the root binder second. A read always uses the root
 * binder: the hook has no read command. A write goes to the hook when it has a command for the
 * toggle; it falls back to the root binder only when the hook did nothing.
 */
class HookFirstTogglePort(
    private val hook: HookTogglePort?,
    private val rootBinder: RootTogglePort,
) : RootTogglePort {
    override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = rootBinder.read(toggle, slot)

    override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite {
        val first = hook ?: return rootBinder.write(toggle, slot, enabled)
        return when (val outcome = first.write(toggle, slot, enabled)) {
            HookOutcome.Applied -> ToggleWrite.Done
            is HookOutcome.NotHandled -> rootBinder.write(toggle, slot, enabled)
            is HookOutcome.Refused -> ToggleWrite.NotWritten(outcome.reason)
            is HookOutcome.Uncertain -> ToggleWrite.Uncertain(outcome.reason)
        }
    }
}

/**
 * [Enable2gReasonPort] with the hook first. The hook call is "allow 2G" or "disallow 2G", so it
 * serves a write that only sets or clears all the 2G bits of the current mask. Any other mask, and
 * every read, uses the root binder.
 */
class HookFirstEnable2gPort(
    private val hook: HookAllow2gPort?,
    private val rootBinder: Enable2gReasonPort,
) : Enable2gReasonPort {
    override suspend fun read(slot: Int): MaskReading = rootBinder.read(slot)

    override suspend fun write(slot: Int, mask: Long): MaskWriting {
        val first = hook ?: return rootBinder.write(slot, mask)
        val current = (rootBinder.read(slot) as? MaskReading.Mask)?.bits ?: return rootBinder.write(slot, mask)
        if (mask == current) return MaskWriting.Done
        val allowed = when {
            mask == (current or NetworkTypeBits.TWO_G) -> true
            mask == (current and NetworkTypeBits.TWO_G.inv()) -> false
            else -> return rootBinder.write(slot, mask)
        }
        // Allowing 2G again takes a restriction away: that is the revert direction.
        return when (val outcome = first.setAllowed(slot, allowed, revert = allowed)) {
            HookOutcome.Applied -> MaskWriting.Done
            is HookOutcome.NotHandled -> rootBinder.write(slot, mask)
            is HookOutcome.Refused -> MaskWriting.NotWritten(outcome.reason)
            is HookOutcome.Uncertain -> MaskWriting.Uncertain(outcome.reason)
        }
    }
}

/** The optional hook paths. The app binds the real ones; without them every call uses the root binder. */
@Module
@InstallIn(SingletonComponent::class)
abstract class HookPathsModule {
    @BindsOptionalOf
    abstract fun hookAllow2g(): HookAllow2gPort
}
