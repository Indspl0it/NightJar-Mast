package dev.nightjar.mast.enforcement.actions.hook_mode

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind

/** The state of one hook of the hook module in the phone process. */
enum class HookModeStatus {
    /** The hook module is not installed or not active. */
    ABSENT,

    /** The hook module is starting. Its hooks are not known yet. */
    STARTING,

    /** The hook module runs, but this hook did not resolve its target method. */
    UNRESOLVED,

    /** The hook is installed and reports OK. */
    READY,
}

/**
 * The mode switch of the hooks in the hook module, one entry per [HookPolicyKind]. The app binds it
 * to the hook policy channel.
 *
 * The hook policy table is one table for every hook, and a push replaces the earlier table. So the
 * binding must change only the entry of the given kind and keep the entries of the other hooks.
 */
interface HookModePort {
    /** The state of the hook of [kind]. */
    suspend fun status(kind: HookPolicyKind): HookModeStatus

    /** The mode of the hook of [kind] that the hook acknowledged last. Null when it is not known. */
    suspend fun mode(kind: HookPolicyKind): HookAction?

    /**
     * Sets the mode of the hook of [kind]. On success the result is [ControlResult.Done] after the
     * hook module acknowledged the change.
     */
    suspend fun setMode(kind: HookPolicyKind, action: HookAction, txn: TxnId): ControlResult
}
