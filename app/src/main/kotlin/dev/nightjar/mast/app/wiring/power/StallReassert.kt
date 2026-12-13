package dev.nightjar.mast.app.wiring.power

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Runs the background exemption again after the app was stalled: once for each session that the
 * bridge ended because the app read nothing for its write time limit (an OEM freezer froze the
 * app). The bridge reports such an end in `HelloAck` at the next connection, and the bridge client
 * counts it since app start ([stalls]). There is no timer: each new count is the event.
 *
 * A new count that comes while a run is in progress is handled after the run. Two stalls that
 * the client counts before a run starts give one run, because one run re-asserts for both.
 *
 * @param stalls The count of stalls since app start. It starts at 0 and never goes down.
 * @param reassert Runs the exemption and returns its result for the log.
 */
class StallReassert(
    private val stalls: Flow<Long>,
    private val reassert: suspend () -> String,
) {
    /** Collects [stalls] until the scope ends. Calls [onResult] with the result of each run. */
    suspend fun watch(onResult: (String) -> Unit) {
        var handled = 0L
        stalls.distinctUntilChanged().collect { count ->
            if (count <= handled) return@collect
            handled = count
            onResult(reassert())
        }
    }

    companion object {
        /** The result when the root shell did not run as root. */
        const val NO_ROOT: String = "no_root"

        /** The result when no step gave a result line. */
        const val NONE: String = "none"

        /**
         * The result text for the log: the result of each step in [names] that has one, joined by
         * commas, [NO_ROOT] without root, or [NONE] when no step has a result.
         */
        fun resultOf(names: List<String>, results: Map<String, String>): String {
            if (results[ROOT_KEY] == "no") return NO_ROOT
            val parts = names.mapNotNull { results[it] }
            return if (parts.isEmpty()) NONE else parts.joinToString(",")
        }

        private const val ROOT_KEY = "root"
    }
}
