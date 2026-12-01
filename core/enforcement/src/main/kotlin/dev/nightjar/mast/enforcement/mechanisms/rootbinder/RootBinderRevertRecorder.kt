package dev.nightjar.mast.enforcement.mechanisms.rootbinder

/**
 * Keeps, outside the app, the request that puts back a framework setting that the root binder
 * changes. The app binds it to the bridge (`KIND_JOURNAL_SYNC`), so that the bridge can put every
 * such setting back after the app is uninstalled.
 *
 * The invoker calls it BEFORE the change. A recorder that throws or does not keep the record does not stop
 * the change. The change goes on, and the user is told "old value not saved" ([UnsavedPriors]).
 *
 * [setting] names one setting, for example `rootbinder:nettype:3:0` (reason code, then SIM slot) or
 * `rootbinder:toggle:4:0` (toggle code, then SIM slot, or `all`). The bridge ties a setting that
 * ends in a SIM slot to the SIM in that slot, so that a SIM swap never puts the value of one SIM on
 * another. [revert] is the encoded root binder request that sets the value from before the change.
 * The bridge keeps the first request for each setting, which holds the stock value. [applied] is
 * the encoded request that makes the change, so that the bridge can tell, before it puts the old
 * value back, whether the setting still has the value that NightJar set.
 */
fun interface RootBinderRevertRecorder {
    /** Records one revert request. It may throw; the invoker then refuses the change. */
    suspend fun record(setting: String, revert: ByteArray, applied: ByteArray)

    companion object {
        /** Records nothing, for tests and builds without a bridge. */
        // An object, not a lambda: the lint opt-in check crashes on a lambda of this interface
        // inside its own companion.
        val NONE: RootBinderRevertRecorder = object : RootBinderRevertRecorder {
            override suspend fun record(setting: String, revert: ByteArray, applied: ByteArray) = Unit
        }
    }
}
