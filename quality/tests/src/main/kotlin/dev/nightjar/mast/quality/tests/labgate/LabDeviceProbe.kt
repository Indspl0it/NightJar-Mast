package dev.nightjar.mast.quality.tests.labgate

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileInputStream

/** Reads the gate keys. Every method returns null instead of throwing. */
interface LabDeviceProbe {
    /**
     * The marker file text: empty when the file is missing or empty, null when the check failed.
     */
    fun markerText(): String?

    /** The device serial number (`ro.serialno`), or null when it could not be read. */
    fun deviceSerial(): String?

    /** The instrumentation argument value, or null when the run did not pass it. */
    fun argument(): String?
}

/**
 * The real probe. The test process cannot read `/data/local/tmp` or every system property
 * itself, so it runs two fixed read-only commands as the shell user through UiAutomation:
 * `cat` of the marker and `getprop ro.serialno`. Neither takes caller input and neither changes
 * anything. The results are cached for the process: they do not change during a run.
 */
class InstrumentationLabDeviceProbe : LabDeviceProbe {
    override fun markerText(): String? = cachedMarker

    override fun deviceSerial(): String? = cachedSerial

    override fun argument(): String? = try {
        InstrumentationRegistry.getArguments().getString(LabDeviceGate.ARGUMENT_KEY)
    } catch (_: Throwable) {
        null
    }

    private companion object {
        /** Largest command output read. The expected answer is one short line. */
        const val MAX_OUTPUT_BYTES = 4 * 1024

        // `cat` prints nothing to stdout for a missing file (the error goes to stderr, which
        // UiAutomation drops), so a missing file and an empty file both read as empty text.
        val cachedMarker: String? by lazy { shellOutput("cat ${LabDeviceGate.MARKER_PATH}") }

        val cachedSerial: String? by lazy {
            shellOutput("getprop ro.serialno")?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun shellOutput(command: String): String? = try {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            readBounded(automation.executeShellCommand(command))
        } catch (_: Throwable) {
            null
        }

        /** The output, or null when it is longer than [MAX_OUTPUT_BYTES] (never a cut answer). */
        fun readBounded(descriptor: ParcelFileDescriptor): String? =
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                val buffer = ByteArray(MAX_OUTPUT_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val read = stream.read(buffer, total, buffer.size - total)
                    if (read < 0) break
                    total += read
                }
                val more = drain(stream)
                if (more) null else String(buffer, 0, total, Charsets.UTF_8)
            }

        /**
         * Reads and discards the rest, so the shell side never blocks on a full pipe. Returns true
         * when there was more output.
         */
        fun drain(stream: FileInputStream): Boolean {
            val scratch = ByteArray(1024)
            var budget = MAX_OUTPUT_BYTES * 16
            var more = false
            while (budget > 0) {
                val read = stream.read(scratch)
                if (read < 0) return more
                if (read > 0) more = true
                budget -= read
            }
            return true
        }
    }
}
