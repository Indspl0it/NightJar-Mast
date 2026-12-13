package dev.nightjar.mast.enforcement.mechanisms.hookpath

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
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

    /**
     * The hook refused the call (the arguments are not valid), or the phone did not take it and kept
     * its value ([Enable2gReasonPort.NOT_TAKEN]). Nothing changed. The next path must not run.
     */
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

/** The answer of a read of the "enable 2G" mask through the hook of the phone process. */
sealed interface HookMaskRead {
    /**
     * The mask that the phone object of the slot holds. [loaded] is false while the phone object has
     * not loaded the SIM's allowed network types from its database (the mask is then a default),
     * null when the build does not show it. [subId] is the active subscription ID of the slot.
     */
    data class Read(val mask: Long, val subId: Int, val loaded: Boolean?) : HookMaskRead

    /** Nothing ran (no hook, no command, busy). The caller uses the next path. */
    data class NotHandled(val reason: String) : HookMaskRead

    /** The hook ran the read and it failed, for example no active subscription in the slot. */
    data class Failed(val reason: String) : HookMaskRead
}

/** The "allow 2G" call of one SIM through the hook of the phone process. */
interface HookAllow2gPort {
    /**
     * Allows ([allowed] true) or disallows 2G on [slot]. [revert] marks a call that puts the stock
     * value back.
     */
    suspend fun setAllowed(slot: Int, allowed: Boolean, revert: Boolean): HookOutcome

    /** Reads the "enable 2G" mask of [slot] in the phone process. The default has no read command. */
    suspend fun read(slot: Int): HookMaskRead = HookMaskRead.NotHandled("no_read_command")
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

    override suspend fun phoneNotReady(toggle: RootToggle, slot: Int?): Boolean = rootBinder.phoneNotReady(toggle, slot)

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
 * serves a write that only sets or clears all the bits of [HOOK_2G] in the current mask. Any other
 * mask, and every read, uses the root binder.
 *
 * The hook sets or clears Android's 2G bitmask, which has no iDEN bit. A mask that also changes the
 * iDEN bit therefore goes to the root binder: the hook would leave that bit as it was.
 */
class HookFirstEnable2gPort(
    private val hook: HookAllow2gPort?,
    private val rootBinder: Enable2gReasonPort,
) : Enable2gReasonPort {
    /**
     * Reads the mask of [slot] in the phone process first: from the phone object of the slot, so no
     * subscription ID mapping can pick another SIM, and with the loaded state of that phone object.
     * A phone object that has not loaded the SIM's saved types gives a default mask, so that read is
     * "not ready" ([NOT_LOADED]), never a value. Without a hook read, the root binder reads.
     */
    override suspend fun read(slot: Int): MaskReading {
        val first = hook ?: return rootBinder.read(slot)
        return when (val read = first.read(slot)) {
            is HookMaskRead.Read ->
                if (read.loaded == false) MaskReading.Unavailable(NOT_LOADED) else MaskReading.Mask(read.mask)
            is HookMaskRead.NotHandled -> rootBinder.read(slot)
            is HookMaskRead.Failed -> rootBinder.read(slot)
        }
    }

    override suspend fun write(slot: Int, mask: Long): MaskWriting {
        val first = hook ?: return rootBinder.write(slot, mask)
        val current = (read(slot) as? MaskReading.Mask)?.bits ?: return rootBinder.write(slot, mask)
        if (mask == current) return MaskWriting.Done
        val allowed = when {
            mask == (current or HOOK_2G) -> true
            mask == (current and HOOK_2G.inv()) -> false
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

    companion object {
        /**
         * The reason of a read while the phone object has not loaded the SIM's allowed network
         * types from its database: its mask is a default, not the SIM's value.
         */
        const val NOT_LOADED: String = PhoneReadiness.NOT_LOADED

        /** The bits that the hook call sets or clears: Android's 2G bitmask, the 2G types without iDEN. */
        val HOOK_2G: Long = NetworkTypeBits.TWO_G and NetworkTypeBits.IDEN.inv()
    }
}

/** The optional hook paths. The app binds the real ones; without them every call uses the root binder. */
@Module
@InstallIn(SingletonComponent::class)
abstract class HookPathsModule {
    @BindsOptionalOf
    abstract fun hookAllow2g(): HookAllow2gPort
}
