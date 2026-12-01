package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.security.NjLog
import javax.inject.Inject

/**
 * The log of the enforcement runtime. Messages name the transaction, the feature and the step.
 * They never hold setting values, because a value can hold an identifier.
 */
interface EnforcementLog {
    /** Logs a problem that the runtime handled. [error] is the cause, when there is one. */
    fun warn(message: String, error: Throwable? = null)
}

/** The log of the app: NjLog (redacted) with the tag `NjEnforcement`. Only the error class is logged. */
class AndroidEnforcementLog @Inject constructor() : EnforcementLog {
    override fun warn(message: String, error: Throwable?) {
        val text = if (error == null) message else "$message (${error::class.java.simpleName})"
        NjLog.w(TAG, text)
    }

    private companion object {
        const val TAG: String = "NjEnforcement"
    }
}
