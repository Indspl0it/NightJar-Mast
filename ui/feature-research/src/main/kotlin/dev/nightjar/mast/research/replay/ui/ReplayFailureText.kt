package dev.nightjar.mast.research.replay.ui

import androidx.annotation.StringRes
import dev.nightjar.mast.ui.research.R

/**
 * The plain sentence for a failed replay.
 *
 * The reason of a failed run is a code, an analyzer problem or an exception type. It goes to the
 * log, never to the screen. A known code gets its own sentence. Anything else gets one general
 * sentence for the kind of failure: a decode failure or a stopped run.
 */
internal object ReplayFailureText {

    /** The sentence for [reason]. [decodeError] is true when the file could not be decoded. */
    @StringRes
    fun of(reason: String, decodeError: Boolean): Int {
        val code = reason.trim()
        return when {
            code == NO_OFFLINE_DECODE -> R.string.research_replay_failed_no_decode
            code == FORMAT -> R.string.research_replay_failed_format
            code.startsWith(NOT_RUNNABLE) -> R.string.research_replay_failed_not_runnable
            code.endsWith(NOT_LOADED) -> R.string.research_replay_failed_not_loaded
            decodeError -> R.string.research_replay_failed_decode
            else -> R.string.research_replay_failed
        }
    }

    private const val NO_OFFLINE_DECODE = "offline_decode_not_in_bridge"
    private const val FORMAT = "format_not_supported"
    private const val NOT_RUNNABLE = "version_not_runnable"
    private const val NOT_LOADED = "analyzer_not_loaded"
}
