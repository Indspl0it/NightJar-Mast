package dev.nightjar.mast.hook.core

/**
 * The logcat writer of the hook module, for lines that the lab reads on the phone (for example a
 * write that a guard dropped). The hook runs in other processes and has no app logger, so it writes
 * here. Like the app logger, it masks every run of [MIN_RUN] or more digits except its last
 * [KEPT_DIGITS], so no identifier reaches the log. It never throws.
 */
object HookAndroidLogSink {
    /** The tag of every hook line. */
    const val TAG: String = "NightJarHook"

    private const val MIN_RUN = 10
    private const val KEPT_DIGITS = 4
    private val DIGIT_RUN = Regex("\\d{$MIN_RUN,}")

    /** Writes [message] at info level under [TAG]. */
    fun info(message: String) {
        try {
            android.util.Log.i(TAG, masked(message))
        } catch (_: Throwable) {
            // Logging is best effort.
        }
    }

    /** [message] with each long digit run masked. */
    fun masked(message: String): String = DIGIT_RUN.replace(message) { run ->
        "*".repeat(run.value.length - KEPT_DIGITS) + run.value.takeLast(KEPT_DIGITS)
    }
}
