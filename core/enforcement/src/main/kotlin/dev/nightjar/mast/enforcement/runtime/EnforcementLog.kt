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

/**
 * The log of the app: NjLog (redacted) with the tag `NjEnforcement`. An error adds its class and its message, cut to
 * [MESSAGE_LIMIT] characters. NjLog masks identifiers in it.
 */
class AndroidEnforcementLog @Inject constructor() : EnforcementLog {
    override fun warn(message: String, error: Throwable?) {
        val text = if (error == null) message else "$message (${describe(error)})"
        NjLog.w(TAG, text)
    }

    private companion object {
        const val TAG: String = "NjEnforcement"
        const val MESSAGE_LIMIT: Int = 200

        fun describe(error: Throwable): String {
            val name = error::class.java.simpleName
            val detail = error.message?.trim()?.take(MESSAGE_LIMIT)
            return if (detail.isNullOrEmpty()) name else "$name: $detail"
        }
    }
}
