package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.ControlResult

/**
 * Logs one line when [this] is a done change whose old value the bridge could not save. The change
 * is applied. [what] names the target, for example a modem setting file path. Returns [this].
 */
internal fun ControlResult.logOldValueNotSaved(tag: String, what: String): ControlResult {
    if (this is ControlResult.Done && oldValueNotSaved) NjLog.w(tag, "Old value not saved for $what. The change was applied.")
    return this
}
