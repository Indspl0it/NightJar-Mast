package dev.nightjar.mast.app.wiring.bridge

import dev.nightjar.mast.core.api.security.NjLog

/**
 * The log line for a change that the bridge applied without saving the old value. The bridge
 * applies such a change and flags the result. The old value is then not available to put back.
 */
internal object OldValueNotSaved {
    /** The log text. The same words are used for every kind of change. */
    const val MESSAGE: String = "Old value not saved. The change was applied."

    /** Logs [MESSAGE] under [tag] when [flagged] is true. */
    fun log(tag: String, flagged: Boolean) {
        if (flagged) NjLog.w(tag, MESSAGE)
    }
}
