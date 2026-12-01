package dev.nightjar.mast.quality.tests.threading

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import dev.nightjar.mast.quality.tests.labgate.LabDeviceRule
import dev.nightjar.mast.quality.tests.smoke.SmokeDevice
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * With the screen off for 1 h (by default), the UI collects nothing, the bridge keeps its batch
 * window (50 ms or less) and the app-side processing runs in batches of 1 s or more.
 *
 * How it judges:
 * - UI: the app UI is in front when the screen goes off. Each minute the app's process state must
 *   not be `TOP` (a resumed activity). The UI collects with lifecycle-aware collection, which stops
 *   when the activity stops, so no UI flow runs while the state is not `TOP`.
 * - Batches: the bridge and the app log one line per batch with the tag [ThreadingDevice.BATCH_TAG]:
 *   `source=bridge window_ms=<n>` and `source=app window_ms=<n>`. Every bridge window in the
 *   screen-off time must be 50 ms or less, every app window 1000 ms or more, and both kinds must be
 *   present: no lines prove nothing, so the test fails.
 * - The app process must not stop or restart during the probe.
 *
 * It changes one device state, the screen, and puts it back: it turns the screen on again at the
 * end when it was on at the start, also after a failure. It changes no setting and nothing in the
 * radio.
 *
 * It is a lab-device test: it never runs on a personal phone. The lab gate skips it on any other
 * device.
 */
@LabDeviceOnly
@RunWith(AndroidJUnit4::class)
class ScreenOffProbeTest {
    @get:Rule(order = Int.MIN_VALUE)
    val labGate = LabDeviceRule()

    private val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun withTheScreenOffTheUiIsIdleAndTheBatchWindowsHold() {
        val args = ThreadingArgs.load()
        val uid = checkNotNull(ThreadingDevice.appUid()) { "The app is not installed." }
        val wasOn = checkNotNull(ThreadingDevice.screenOn()) { "The screen state could not be read." }

        SmokeDevice.startApp()
        check(device.wait(Until.hasObject(By.pkg(SmokeDevice.APP_PACKAGE)), APP_WAIT_MS) == true) {
            "The app window did not come to the front."
        }
        val pids = SmokeDevice.pidsOf(SmokeDevice.APP_PACKAGE)
        check(pids.isNotEmpty()) { "The app process does not run." }

        val problems = ArrayList<String>()
        val batches = BatchStats()
        var mark = checkNotNull(SmokeDevice.clockMark()) { "The device clock could not be read." }
        try {
            ThreadingDevice.sleep()
            check(waitForScreen(on = false)) { "The screen did not turn off." }
            val end = SystemClock.elapsedRealtime() + args.screenOffMinutes * MS_PER_MINUTE
            var samples = 0
            while (true) {
                SystemClock.sleep(SAMPLE_MS)
                samples++
                val state = ThreadingDevice.procState(uid)
                when {
                    state == null -> problems += "Sample $samples: the process state could not be read."
                    state in UI_ACTIVE_STATES -> problems += "Sample $samples: the app UI is active ($state)."
                }
                if (ThreadingDevice.screenOn() == true) problems += "Sample $samples: the screen turned on."
                // Read the batch lines each minute: an hour of lines does not fit in the log buffer.
                val next = SmokeDevice.clockMark()
                batches.add(ThreadingDevice.logSince(mark, ThreadingDevice.BATCH_TAG))
                if (next != null) mark = next
                if (SmokeDevice.pidsOf(SmokeDevice.APP_PACKAGE) != pids) {
                    problems += "The app process stopped or restarted."
                    break
                }
                if (SystemClock.elapsedRealtime() >= end) break
            }
            problems += batches.problems()
        } finally {
            if (wasOn) {
                ThreadingDevice.wake()
                waitForScreen(on = true)
            }
        }
        if (problems.isNotEmpty()) fail(problems.distinct().take(MAX_REPORTED).joinToString("; "))
    }

    private fun waitForScreen(on: Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + SCREEN_WAIT_MS
        while (true) {
            if (ThreadingDevice.screenOn() == on) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            SystemClock.sleep(POLL_MS)
        }
    }

    private companion object {
        const val APP_WAIT_MS = 15_000L
        const val SCREEN_WAIT_MS = 5_000L
        const val POLL_MS = 250L
        const val SAMPLE_MS = 60_000L
        const val MS_PER_MINUTE = 60_000L
        const val MAX_REPORTED = 20
        const val BRIDGE_MAX_WINDOW_MS = 50L
        const val APP_MIN_WINDOW_MS = 1_000L

        /** Process states in which an activity of the app is resumed, so its UI can collect. */
        val UI_ACTIVE_STATES: Set<String> = setOf("TOP", "BOUND_TOP")
    }

    /** The batch windows seen in the screen-off time: counts, the widest bridge and the shortest app window. */
    private class BatchStats {
        private var bridgeCount = 0L
        private var appCount = 0L
        private var bridgeMaxMs = Long.MIN_VALUE
        private var appMinMs = Long.MAX_VALUE

        fun add(lines: List<String>) {
            for (batch in lines.mapNotNull(ThreadingDevice::batchOf)) {
                when (batch.source) {
                    "bridge" -> {
                        bridgeCount++
                        bridgeMaxMs = maxOf(bridgeMaxMs, batch.windowMs)
                    }
                    "app" -> {
                        appCount++
                        appMinMs = minOf(appMinMs, batch.windowMs)
                    }
                }
            }
        }

        fun problems(): List<String> {
            val problems = ArrayList<String>()
            if (bridgeCount == 0L) {
                problems += "No bridge batch line in the screen-off time: the bridge window is not judged."
            } else if (bridgeMaxMs > BRIDGE_MAX_WINDOW_MS) {
                problems += "A bridge batch window was $bridgeMaxMs ms; the limit is $BRIDGE_MAX_WINDOW_MS ms."
            }
            if (appCount == 0L) {
                problems += "No app batch line in the screen-off time: the app batching is not judged."
            } else if (appMinMs < APP_MIN_WINDOW_MS) {
                problems += "An app batch window was $appMinMs ms; " +
                    "app-side batches must be $APP_MIN_WINDOW_MS ms or more."
            }
            return problems
        }
    }
}
