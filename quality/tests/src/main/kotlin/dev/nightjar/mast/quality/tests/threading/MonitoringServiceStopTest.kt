package dev.nightjar.mast.quality.tests.threading

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import dev.nightjar.mast.quality.tests.labgate.LabDeviceRule
import dev.nightjar.mast.quality.tests.smoke.SmokeDevice
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * When the user turns monitoring off in Settings, the app's foreground service stops within 5 s,
 * as `dumpsys activity services` shows.
 *
 * The test changes one app setting and puts it back: it reads the monitoring switch first, turns
 * monitoring on if it was off (and waits for the service), turns it off, measures, and at the end
 * sets the switch to its first value again, also after a failure. It changes no phone setting and
 * nothing in the radio.
 *
 * It is a lab-device test: it never runs on a personal phone. The lab gate skips it on any other
 * device.
 */
@LabDeviceOnly
@RunWith(AndroidJUnit4::class)
class MonitoringServiceStopTest {
    @get:Rule(order = Int.MIN_VALUE)
    val labGate = LabDeviceRule()

    private val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun turningMonitoringOffStopsTheForegroundServiceWithinFiveSeconds() {
        val args = ThreadingArgs.load()
        val switchText = args.text(ThreadingArgs.KEY_MONITORING_SWITCH)
        val settingsText = args.text(ThreadingArgs.KEY_HEALTH_SETTINGS)

        val wasOn = checkNotNull(openSwitch(settingsText, switchText)?.let(::isOn)) {
            "The monitoring switch was not found on Settings."
        }
        try {
            if (!wasOn) {
                setSwitch(settingsText, switchText, on = true)
                check(waitFor(SERVICE_START_WAIT_MS) { ThreadingDevice.appForegroundServices().isNotEmpty() }) {
                    "Monitoring is on, but no foreground service of the app started."
                }
            }
            check(ThreadingDevice.appForegroundServices().isNotEmpty()) {
                "Monitoring is on, but the app has no foreground service. Nothing to measure."
            }

            val switchedAt = setSwitch(settingsText, switchText, on = false)
            val left = (STOP_LIMIT_MS - (SystemClock.elapsedRealtime() - switchedAt)).coerceAtLeast(0L)
            val stopped = waitFor(left) { ThreadingDevice.appForegroundServices().isEmpty() }
            val tookMs = SystemClock.elapsedRealtime() - switchedAt
            assertTrue(
                "The foreground service still runs ${STOP_LIMIT_MS / 1000} s after monitoring was turned off: " +
                    ThreadingDevice.appForegroundServices().joinToString(),
                stopped && tookMs <= STOP_LIMIT_MS,
            )
        } finally {
            // Put the setting back, also after a failure.
            setSwitch(settingsText, switchText, on = wasOn)
        }
    }

    /** Opens Settings through Health and returns the monitoring switch row, or null. */
    private fun openSwitch(settingsText: String, switchText: String): UiObject2? {
        SmokeDevice.openLink(HEALTH_LINK)
        val row = device.wait(Until.findObject(By.pkg(SmokeDevice.APP_PACKAGE).text(settingsText)), WAIT_MS)
            ?: return null
        row.click()
        device.waitForIdle()
        return device.wait(Until.findObject(By.pkg(SmokeDevice.APP_PACKAGE).text(switchText)), WAIT_MS)
    }

    /** The checked state of the switch that belongs to [label]: the row, a parent or a child. */
    private fun isOn(label: UiObject2): Boolean? = checkable(label)?.isChecked

    private fun checkable(label: UiObject2): UiObject2? {
        if (label.isCheckable) return label
        label.findObject(By.checkable(true))?.let { return it }
        var parent: UiObject2? = label.parent
        var depth = 0
        while (parent != null && depth < MAX_PARENT_DEPTH) {
            if (parent.isCheckable) return parent
            parent.findObject(By.checkable(true))?.let { return it }
            parent = parent.parent
            depth++
        }
        return null
    }

    /**
     * Sets the monitoring switch to [on] and checks it. Returns the elapsed time of the press, or of
     * the call when the switch had that value already.
     */
    private fun setSwitch(settingsText: String, switchText: String, on: Boolean): Long {
        val label = checkNotNull(openSwitch(settingsText, switchText)) { "The monitoring switch was not found." }
        val target = checkNotNull(checkable(label)) { "The monitoring row has no switch." }
        val pressedAt = SystemClock.elapsedRealtime()
        if (target.isChecked != on) {
            target.click()
            device.waitForIdle()
            // Read the switch again from a new node: the old node can be stale after the press.
            val now = device.findObject(By.pkg(SmokeDevice.APP_PACKAGE).text(switchText))?.let(::isOn)
            check(now == on) { "The monitoring switch did not change to ${if (on) "on" else "off"}." }
        }
        return pressedAt
    }

    private fun waitFor(limitMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + limitMs
        while (true) {
            if (condition()) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            SystemClock.sleep(POLL_MS)
        }
    }

    private companion object {
        const val HEALTH_LINK = "nightjar-mast://health"
        const val WAIT_MS = 5_000L
        const val SERVICE_START_WAIT_MS = 30_000L
        const val STOP_LIMIT_MS = 5_000L
        const val POLL_MS = 250L
        const val MAX_PARENT_DEPTH = 3
    }
}
