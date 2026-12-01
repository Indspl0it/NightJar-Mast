package dev.nightjar.mast.quality.tests

import android.util.Log
import dev.nightjar.mast.core.api.security.NjLog

/**
 * The test log line of the device tests, written through the redacting logger.
 *
 * The harness reads these lines from logcat, so the lines must reach logcat in a test process
 * that has no application class of NightJar. [QualityAndroidLogSink] is installed on first use
 * when the logger still has its default sink. A sink that the app installed stays.
 */
object QualityLog {
    /** Writes one info line with [tag]. */
    fun i(tag: String, message: String) {
        QualityAndroidLogSink.ensureInstalled()
        NjLog.i(tag, message)
    }
}

/** Writes the finished lines of [NjLog] to logcat. */
class QualityAndroidLogSink : NjLog.Sink {
    override fun write(level: NjLog.Level, tag: String, message: String) {
        Log.println(PRIORITIES.getValue(level), tag, message)
    }

    companion object {
        private val PRIORITIES = mapOf(
            NjLog.Level.VERBOSE to Log.VERBOSE,
            NjLog.Level.DEBUG to Log.DEBUG,
            NjLog.Level.INFO to Log.INFO,
            NjLog.Level.WARN to Log.WARN,
            NjLog.Level.ERROR to Log.ERROR,
            NjLog.Level.ASSERT to Log.ASSERT,
        )

        /** Replaces the default standard error sink. Does nothing when another sink is set. */
        fun ensureInstalled() {
            if (NjLog.sink === NjLog.STDERR_SINK) NjLog.sink = QualityAndroidLogSink()
        }
    }
}
