package dev.nightjar.mast.quality.tests.failure.radio

import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.quality.tests.security.DeviceShell
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The shell side of the real modem restart test: find the modem remote processor, read its state,
 * stop and start it, wait for no call, and read the bridge log.
 *
 * The only writes are [stop] and [start]: the fixed words `stop` and `start` into the `state` file
 * of the one remote processor whose name is `modem` or `mpss`. They need a lab device where the
 * shell UID has root. The debugfs crash path is never used. As in [RadioShell], the root script
 * uses `${IFS}` between its words because UiAutomation splits a command on spaces.
 */
internal object ModemRestartShell {
    private const val REMOTEPROC_DIR = "/sys/class/remoteproc"
    private val MODEM_NAMES = setOf("modem", "mpss")
    private val PROC_DIR = Regex("remoteproc[0-9]{1,3}")
    private const val READ_PHONE_STATE = "android.permission.READ_PHONE_STATE"
    private const val IDLE_CALL_STATE = "0"
    const val BRIDGE_LOG_TAG: String = "NjBridge"

    /** A remote processor folder name, for example `remoteproc2`. */
    @JvmInline
    value class Remoteproc(val dir: String) {
        init {
            require(PROC_DIR.matches(dir)) { "Not a remote processor folder: $dir" }
        }
    }

    /**
     * The one remote processor whose name is `modem` or `mpss`. Null when there is none. Fails
     * when there is more than one, because the test must never guess which one to restart.
     */
    fun findModem(): Remoteproc? {
        val dirs = root("ls\${IFS}$REMOTEPROC_DIR").split(Regex("""\s+""")).filter { PROC_DIR.matches(it) }
        val modems = dirs.filter { dir ->
            root("cat\${IFS}$REMOTEPROC_DIR/$dir/name").trim().lowercase() in MODEM_NAMES
        }
        check(modems.size <= 1) { "More than one modem remote processor: $modems. Nothing was restarted." }
        return modems.singleOrNull()?.let { Remoteproc(it) }
    }

    /** The state text of [proc], for example `running` or `offline`. */
    fun state(proc: Remoteproc): String = root("cat\${IFS}$REMOTEPROC_DIR/${proc.dir}/state").trim()

    /** Stops the modem. The caller must call [start] in a finally block. */
    fun stop(proc: Remoteproc) = write(proc, "stop")

    /** Starts the modem. */
    fun start(proc: Remoteproc) = write(proc, "start")

    private fun write(proc: Remoteproc, word: String) {
        DeviceShell.run("su -c echo\${IFS}$word>$REMOTEPROC_DIR/${proc.dir}/state")
    }

    /**
     * True when no call of any kind is active now (one read, no waiting):
     * - every phone of the telephony registry reports call state idle (no line counts as not idle),
     * - the phone is not in emergency callback mode.
     */
    fun callIdle(): Boolean {
        val callStates = DeviceShell.run("dumpsys telephony.registry").lineSequence()
            .mapNotNull { CALL_STATE.find(it)?.groupValues?.get(1) }
            .toList()
        if (callStates.isEmpty() || callStates.any { it != IDLE_CALL_STATE }) return false
        return !DeviceShell.run("getprop ril.cdma.inecmmode").trim().equals("true", ignoreCase = true)
    }

    /**
     * Waits up to [timeoutMs] for the call state event "idle" of the phone. It registers a
     * telephony callback, which reports the state at once and at each change, and it sleeps on a
     * latch until that event comes. There is no poll. Returns true when the event came, false when
     * the time ran out or the callback could not be registered.
     */
    fun awaitCallIdle(timeoutMs: Long): Boolean {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val telephony = instrumentation.targetContext.getSystemService(TelephonyManager::class.java) ?: return false
        val idle = CountDownLatch(1)
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                if (state == TelephonyManager.CALL_STATE_IDLE) idle.countDown()
            }
        }
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity(READ_PHONE_STATE)
        return try {
            telephony.registerTelephonyCallback(Runnable::run, callback)
            try {
                idle.await(timeoutMs, TimeUnit.MILLISECONDS)
            } finally {
                telephony.unregisterTelephonyCallback(callback)
            }
        } catch (e: SecurityException) {
            false
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }

    /** One bridge log line: its wall time, its level letter and its text. */
    data class LogLine(val wallMs: Long, val level: Char, val text: String)

    /** The bridge log lines in the logcat buffer from [sinceWallMs] on. Lines that do not parse are left out. */
    fun bridgeLog(sinceWallMs: Long): List<LogLine> =
        DeviceShell.run("logcat -d -v epoch -s $BRIDGE_LOG_TAG:I").lineSequence()
            .mapNotNull { parse(it) }
            .filter { it.wallMs >= sinceWallMs }
            .toList()

    /** Parses one `-v epoch` line: `<seconds.millis> <pid> <tid> <level> <tag>: <text>`. */
    internal fun parse(line: String): LogLine? {
        val match = LOG_LINE.find(line) ?: return null
        val seconds = match.groupValues[1].toDoubleOrNull() ?: return null
        val level = match.groupValues[2].firstOrNull() ?: return null
        return LogLine((seconds * MS_PER_SECOND).toLong(), level, match.groupValues[3])
    }

    private fun root(script: String): String {
        require(script.none(Char::isWhitespace)) { "No spaces allowed in a root script" }
        return DeviceShell.run("su -c $script")
    }

    private const val MS_PER_SECOND = 1_000.0
    private val CALL_STATE = Regex("""mCallState=(-?\d+)""")
    private val LOG_LINE = Regex("""^\s*(\d+\.\d+)\s+\d+\s+\d+\s+([VDIWEF])\s+$BRIDGE_LOG_TAG\s*:\s?(.*)$""")
}
