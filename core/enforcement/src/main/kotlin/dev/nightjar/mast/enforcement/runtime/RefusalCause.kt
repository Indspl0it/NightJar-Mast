package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.dal.api.plugin.RefuseReason

/**
 * Why a change did not run, as a type. Callers decide from this value and never from the text of
 * the reason, which is for display only and can change.
 *
 * @property standing true when the cause stays until something changes (a hook that is not linked,
 *   a missing capability or backup, a write that failed). The caller waits for the event that
 *   clears it. False when the next try can pass by itself (the value moved, a check failed).
 */
enum class RefusalCause(val standing: Boolean) {
    /** A hook in the phone or system process is not linked to the app, or does not report ready. */
    HOOK_NOT_LINKED(true),

    /** The quiet loop guard of the automatic changes (the signalling cap or a bound rate check). */
    LOOP_GUARD(true),

    /** The phone or the profile cannot do this change now. */
    CAPABILITY_MISSING(true),

    /** The item is not on the allow list, or it is never touched. */
    NOT_PERMITTED(true),

    /** The device or backend does not support the change. */
    UNSUPPORTED(true),

    /** The value moved between the plan and the apply. */
    VALUE_MOVED(false),

    /** The write was tried and did not give the wanted value. It is reported and not tried again until an event clears it. */
    APPLY_FAILED(true),

    /** A check failed, did not answer, or threw. */
    CHECK_ERROR(false),

    /**
     * A part that every change needs is not ready: the journal is not resolved yet, an older change
     * of the same setting is still open, or the bridge link is down. It is no property of the
     * action, so it never reads as a missing capability or a missing hook. The next pass tries
     * again, and the resolver and the link send their own event when they are ready.
     */
    NOT_READY(false),

    /**
     * The change takes effect only at a modem start, and the modem put its own value back at its start. The
     * runtime never gives this cause: the reconciler sets it after a modem restart. It stays until the user
     * changes the feature or the phone is updated.
     */
    MODEM_RESTORES_VALUE(true),
    ;

    companion object {
        /** The cause of a refusal with [reason]. [hookDependent] tells that the action needs a hook. */
        fun of(reason: RefuseReason, hookDependent: Boolean): RefusalCause = when (reason) {
            RefuseReason.NOT_ALLOW_LISTED, RefuseReason.NEVER_TOUCH -> NOT_PERMITTED
            RefuseReason.PREV_MISMATCH -> VALUE_MOVED
            RefuseReason.RATE_LIMITED -> LOOP_GUARD
            RefuseReason.NO_TXN -> CHECK_ERROR
            RefuseReason.NOT_AVAILABLE -> if (hookDependent) HOOK_NOT_LINKED else CAPABILITY_MISSING
        }

        /**
         * The cause of a refusal by a check that every change passes (the journal, the bridge link,
         * the call and emergency checks). A "not available" answer there says the system is not
         * ready. It says nothing about the capability of the action or about a hook.
         */
        fun ofBoundCheck(reason: RefuseReason): RefusalCause = when (reason) {
            RefuseReason.NOT_AVAILABLE -> NOT_READY
            else -> of(reason, hookDependent = false)
        }
    }
}

/**
 * Marks an action that needs a hook in the phone or system process. Its "not available" refusal
 * then has the cause [RefusalCause.HOOK_NOT_LINKED].
 */
interface HookDependentAction
