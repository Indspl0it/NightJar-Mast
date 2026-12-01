package dev.nightjar.mast.app.logging

import android.util.Log
import dev.nightjar.mast.core.api.security.NjLog

/**
 * Writes the redacted lines of [NjLog] to logcat. NjLog masks identifiers before a line reaches
 * this sink, so this is the only class of the app that calls `android.util.Log`.
 */
class AndroidLogSink : NjLog.Sink {
    override fun write(level: NjLog.Level, tag: String, message: String) {
        val priority = when (level) {
            NjLog.Level.VERBOSE -> Log.VERBOSE
            NjLog.Level.DEBUG -> Log.DEBUG
            NjLog.Level.INFO -> Log.INFO
            NjLog.Level.WARN -> Log.WARN
            NjLog.Level.ERROR -> Log.ERROR
            NjLog.Level.ASSERT -> Log.ASSERT
        }
        Log.println(priority, tag, message)
    }

    companion object {
        /** Sends the log lines of the app to logcat. */
        fun install() {
            NjLog.sink = AndroidLogSink()
        }
    }
}
