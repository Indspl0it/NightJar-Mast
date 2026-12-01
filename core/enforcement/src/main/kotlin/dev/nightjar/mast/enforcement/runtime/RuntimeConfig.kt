package dev.nightjar.mast.enforcement.runtime

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The limits of the enforcement runtime.
 *
 * @property readTimeout the longest time for one observe, plan, preflight or verify call of an
 *   action. A call that takes longer counts as "not known".
 * @property writeTimeout the longest time for one apply or revert call. Actions bound their own
 *   writes (see `guardedApply`); this outer limit only stops an action that does not. A write that
 *   takes longer counts as uncertain: the runtime then reads the setting to find what happened.
 */
data class RuntimeConfig(
    val readTimeout: Duration,
    val writeTimeout: Duration,
) {
    init {
        require(readTimeout.isPositive() && readTimeout.isFinite()) { "The read timeout must be positive." }
        require(writeTimeout.isPositive() && writeTimeout.isFinite()) { "The write timeout must be positive." }
    }

    companion object {
        /** The limits that the app uses. */
        val DEFAULT: RuntimeConfig = RuntimeConfig(
            readTimeout = 10.seconds,
            writeTimeout = 30.seconds,
        )
    }
}
