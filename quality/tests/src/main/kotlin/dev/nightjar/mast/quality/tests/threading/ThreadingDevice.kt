package dev.nightjar.mast.quality.tests.threading

import dev.nightjar.mast.quality.tests.security.DeviceShell
import dev.nightjar.mast.quality.tests.smoke.SmokeDevice

/**
 * Device queries of the threading and power tests, through the shell UID, and the parsers of
 * their output. The parsers are pure functions and never throw on odd output: what they cannot
 * read gives an empty or null answer, which the tests count as "not judged".
 */
internal object ThreadingDevice {
    /** The log tag of the app's StrictMode line at process start. */
    const val STRICT_MODE_TAG: String = "NjStrictMode"

    /** The text of the StrictMode line when the debug policy is armed. */
    const val STRICT_MODE_ARMED: String = "armed"

    /** The log tag of the batch lines of the bridge and of the app-side processing. */
    const val BATCH_TAG: String = "NjBatch"

    private const val MAX_LINES = 20_000

    /** The UID of the app, or null when the package is not installed. */
    fun appUid(): Int? = uidOf(DeviceShell.run("cmd package list packages -U ${SmokeDevice.APP_PACKAGE}"))

    /** The process state name of [uid], for example `TOP` or `FOREGROUND_SERVICE`, or null. */
    fun procState(uid: Int): String? = procStateOf(DeviceShell.run("cmd activity get-uid-state $uid"))

    /** The foreground services of the app now. */
    fun appForegroundServices(): List<String> {
        val output = DeviceShell.run("dumpsys activity services ${SmokeDevice.APP_PACKAGE}")
        return foregroundServicesOf(output, SmokeDevice.APP_PACKAGE)
    }

    /** True when the screen is on (the device is awake), false when it sleeps, null when unknown. */
    fun screenOn(): Boolean? = wakefulnessAwake(DeviceShell.run("dumpsys power"))

    /** Turns the screen off. */
    fun sleep() {
        DeviceShell.run("input keyevent KEYCODE_SLEEP")
    }

    /** Turns the screen on. */
    fun wake() {
        DeviceShell.run("input keyevent KEYCODE_WAKEUP")
    }

    /** The lines of [tag] in the log since [mark], in the brief format. */
    fun logSince(mark: String, tag: String): List<String> =
        DeviceShell.run("logcat -d -v brief -T $mark -s $tag:*").lineSequence().take(MAX_LINES).toList()

    /** The lines of [tag] in the whole log buffer, in the brief format. */
    fun logAll(tag: String): List<String> =
        DeviceShell.run("logcat -d -v brief -s $tag:*").lineSequence().take(MAX_LINES).toList()

    /** The UID in the output of `cmd package list packages -U`, for the app package only. */
    fun uidOf(output: String): Int? = output.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("package:${SmokeDevice.APP_PACKAGE} ") }
        ?.let { UID.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }

    /** The state name in the output of `cmd activity get-uid-state`, for example `TOP`. */
    fun procStateOf(output: String): String? = PROC_STATE.find(output)?.groupValues?.getOrNull(1)

    /**
     * The components of the foreground services of [pkg] in the output of `dumpsys activity
     * services`. A service is a block that starts with `* ServiceRecord{`; it is in the foreground
     * when its block holds `isForeground=true`.
     */
    fun foregroundServicesOf(output: String, pkg: String): List<String> {
        val result = ArrayList<String>()
        var component: String? = null
        var foreground = false
        fun close() {
            val name = component
            if (name != null && foreground) result += name
        }
        for (raw in output.lineSequence().take(MAX_LINES)) {
            val line = raw.trim()
            if (line.startsWith("* ServiceRecord{")) {
                close()
                component = SERVICE.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("$pkg/") }
                foreground = false
            } else if (component != null && line.contains("isForeground=true")) {
                foreground = true
            }
        }
        close()
        return result
    }

    /** True for `mWakefulness=Awake`, false for `Asleep`, `Dozing` or `Dreaming`, null when absent. */
    fun wakefulnessAwake(output: String): Boolean? {
        val value = WAKEFULNESS.find(output)?.groupValues?.getOrNull(1) ?: return null
        return value == "Awake"
    }

    /** The PID in a brief log line, for example `I/NjStrictMode( 1234): armed`, or null. */
    fun pidOf(line: String): Int? = BRIEF_PID.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()

    /** One batch line: its source (`bridge` or `app`) and its window in milliseconds. */
    data class Batch(val source: String, val windowMs: Long)

    /** The batch in a line `source=<bridge|app> window_ms=<n>`, or null. */
    fun batchOf(line: String): Batch? {
        val match = BATCH.find(line) ?: return null
        val source = match.groupValues.getOrNull(1) ?: return null
        val window = match.groupValues.getOrNull(2)?.toLongOrNull() ?: return null
        return Batch(source, window)
    }

    private val UID = Regex("\\buid:(\\d{1,9})\\b")
    private val PROC_STATE = Regex("\\(([A-Z_]{2,40})\\)")
    private val SERVICE = Regex("\\bu\\d+ ([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)")
    private val WAKEFULNESS = Regex("mWakefulness=([A-Za-z]+)")
    private val BRIEF_PID = Regex("^[VDIWEFA]/[^(]*\\(\\s*(\\d{1,9})\\)")
    private val BATCH = Regex("\\bsource=(bridge|app) window_ms=(\\d{1,9})\\b")
}
