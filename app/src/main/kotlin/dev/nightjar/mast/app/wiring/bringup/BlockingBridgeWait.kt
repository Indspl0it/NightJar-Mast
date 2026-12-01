package dev.nightjar.mast.app.wiring.bringup

import android.os.Looper
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The blocking wait the bridge launcher needs after it starts the bridge: it blocks the calling
 * thread until [isUp] holds for a value of [states], or until the time ends. The launcher runs
 * on the watchdog executor thread. The wait must never run on the main thread, because a blocked
 * main thread freezes the app.
 *
 * On the main thread, a debug build fails at once with [IllegalStateException]. A release build
 * writes a warning and returns false without waiting, so the app keeps running.
 */
internal class BlockingBridgeWait<T>(
    private val states: Flow<T>,
    private val isUp: (T) -> Boolean,
    private val onMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
    private val failLoudly: Boolean,
) {
    /** Returns true when the bridge is up before [timeoutMs] ends. */
    fun await(timeoutMs: Long): Boolean {
        if (onMainThread()) {
            check(!failLoudly) { "The bridge wait must not run on the main thread." }
            NjLog.w(TAG, "The bridge wait was called on the main thread. It does not wait.")
            return false
        }
        return runBlocking { withTimeoutOrNull(timeoutMs) { states.first(isUp) } != null }
    }

    private companion object {
        const val TAG = "BlockingBridgeWait"
    }
}
