package dev.nightjar.mast.quality.tests.security

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Shell commands through UiAutomation. They run with the shell UID, so they can read logcat and
 * query packages that the test APK itself cannot see. UiAutomation splits the command on spaces
 * and uses no shell, so arguments must not contain spaces or quotes.
 */
internal object DeviceShell {

    /** Upper bound for one command output, so a runaway log cannot exhaust the test heap. */
    private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024

    fun run(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val descriptor: ParcelFileDescriptor = automation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { readBounded(it) }
    }

    /**
     * Device clock as "seconds.millis" since 1970. `logcat -T` takes this form, and it has no
     * space in it. Returns null when the output is not a number.
     */
    fun epochMark(): String? {
        val seconds = run("date +%s").trim()
        return if (seconds.isNotEmpty() && seconds.all(Char::isDigit)) "$seconds.000" else null
    }

    /**
     * Bridge log lines that report an authentication reject since [mark]. The bridge logs one line
     * per reject, so the count is the growth of its reject counter. With [reason], only lines that
     * end with that reason count.
     */
    fun bridgeRejectsSince(mark: String, reason: String? = null): Int =
        run("logcat -d -v threadtime -T $mark -s NjBridge:*")
            .lineSequence()
            .count { line ->
                line.contains("NjBridge") && line.contains("AUTH_REJECT") &&
                    (reason == null || line.trimEnd().endsWith(reason))
            }

    private fun readBounded(stream: InputStream): String {
        val buffer = ByteArray(64 * 1024)
        val out = ByteArrayOutputStream()
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            val room = MAX_OUTPUT_BYTES - out.size()
            // Past the bound, keep reading so the shell command can end, but keep nothing more.
            if (room > 0) out.write(buffer, 0, minOf(read, room))
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
