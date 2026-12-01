package dev.nightjar.mast.recorder.runtime

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context

/**
 * The end of an earlier run of the app process, as the system recorded it.
 *
 * @property wallMs the wall time at which the process ended.
 */
data class ProcessExit(val wallMs: Long)

/**
 * Tells when an earlier run of the app process ended. The system keeps this record, so the
 * recorder needs no periodic write to find the end of a process that was killed.
 */
fun interface ProcessExitSource {
    /**
     * The end of the last earlier process of the app, when it is not before [afterWallMs], or null
     * when the system has no such record. Never throws.
     */
    fun lastExitAfter(afterWallMs: Long): ProcessExit?
}

/** A source without records: the gap then starts at the last mark. */
object NoProcessExits : ProcessExitSource {
    override fun lastExitAfter(afterWallMs: Long): ProcessExit? = null
}

/**
 * Reads the exit records of the system ([ActivityManager.getHistoricalProcessExitReasons]). The
 * record has the exit time and the reason. Only the exit time is used. The records of other apps
 * are never visible, and the call needs no permission.
 */
class ActivityManagerExitSource(private val context: Context) : ProcessExitSource {
    override fun lastExitAfter(afterWallMs: Long): ProcessExit? = try {
        val manager = context.getSystemService(ActivityManager::class.java)
        val exits: List<ApplicationExitInfo> =
            manager?.getHistoricalProcessExitReasons(context.packageName, 0, MAX_RECORDS).orEmpty()
        exits.asSequence()
            .filter { it.processName == context.packageName && it.timestamp >= afterWallMs }
            .maxOfOrNull { it.timestamp }
            ?.let { ProcessExit(it) }
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        null
    }

    private companion object {
        const val MAX_RECORDS = 8
    }
}
