package dev.nightjar.mast.enforcement.restore

/**
 * An action that can read a value that it cannot write. Such a value can be the previous value of
 * a journal record, for example when the action read an incomplete state of its own parts before
 * a change. A revert to that value cannot put the value back. The action then puts back the value
 * that [revertTarget] gives, and the journal reverter writes and checks that value instead.
 */
interface RevertTarget {
    /**
     * The value that a revert to [previous] leaves on the phone. It is [previous] for each value
     * that the action can write. The result must be in the canonical form of the action.
     */
    fun revertTarget(previous: String): String
}
