package dev.nightjar.mast.quality.tests.threading

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.nightjar.mast.quality.levels.DeviceSmoke
import dev.nightjar.mast.quality.tests.smoke.SmokeDevice
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The debug app with StrictMode (detect all, death on disk or network work on the main thread)
 * visits every screen for 10 minutes (by default) and does not crash.
 *
 * Proof that StrictMode is armed: the debug app logs one line `armed` with the tag
 * [ThreadingDevice.STRICT_MODE_TAG] at process start, and the test needs that line from the app
 * process that runs now. Without it the run proves nothing, so the test fails.
 *
 * Screens: Status, Protect, Health and the Lockdown sheet through app links; Timeline and Map
 * through their bottom bar tabs; Settings through the Health row. The tabs and the Settings row
 * need their texts from the host; a screen without its text is reported and fails the test.
 *
 * Read-only on every device, also a personal phone: it opens screens and goes back, and it never
 * presses an action. The Lockdown sheet closes with Back, never with its button.
 */
@RunWith(AndroidJUnit4::class)
class StrictModeScreensTest {
    private val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @DeviceSmoke
    @Test
    fun everyScreenRunsUnderStrictModeWithoutACrash() {
        val args = ThreadingArgs.load()
        val mark = requireNotNull(SmokeDevice.clockMark()) { "The device clock could not be read." }
        SmokeDevice.startApp()
        check(device.wait(Until.hasObject(By.pkg(SmokeDevice.APP_PACKAGE)), APP_WAIT_MS) == true) {
            "The app window did not come to the front."
        }
        val pids = SmokeDevice.pidsOf(SmokeDevice.APP_PACKAGE)
        check(pids.isNotEmpty()) { "The app process does not run." }
        val armed = ThreadingDevice.logAll(ThreadingDevice.STRICT_MODE_TAG).any { line ->
            val pid = ThreadingDevice.pidOf(line)
            line.trimEnd().endsWith(ThreadingDevice.STRICT_MODE_ARMED) && pid != null && pid in pids
        }
        check(armed) {
            "The app process did not log that StrictMode is armed. Install the debug build and start it fresh."
        }

        val problems = ArrayList<String>()
        val end = SystemClock.elapsedRealtime() + args.strictModeMinutes * MS_PER_MINUTE
        var rounds = 0
        while (SystemClock.elapsedRealtime() < end && rounds < MAX_ROUNDS) {
            visitAll(args, problems)
            rounds++
            if (SmokeDevice.pidsOf(SmokeDevice.APP_PACKAGE) != pids) {
                problems += "The app process stopped or restarted in round $rounds."
                break
            }
            val crashes = SmokeDevice.crashLinesSince(mark)
            if (crashes.isNotEmpty()) {
                problems += "${crashes.size} crash log lines name the app: ${crashes.first()}"
                break
            }
        }
        if (problems.isNotEmpty()) fail(problems.distinct().joinToString("; "))
    }

    private fun visitAll(args: ThreadingArgs, problems: MutableList<String>) {
        for ((name, link) in LINKS) {
            SmokeDevice.openLink(link)
            if (!appInFront()) problems += "$name: the app is not in front after its link."
            if (name == "Lockdown sheet") back()
        }
        for (key in ThreadingArgs.TAB_KEYS) {
            SmokeDevice.openLink(STATUS_LINK)
            val text = args.textOrNull(key)
            if (text == null) {
                problems += "No text for the tab $key, so its screen was not visited."
                continue
            }
            if (!press(text)) problems += "The tab $key was not found."
        }
        SmokeDevice.openLink(HEALTH_LINK)
        val settings = args.textOrNull(ThreadingArgs.KEY_HEALTH_SETTINGS)
        if (settings == null) {
            problems += "No text for the Settings row, so Settings was not visited."
        } else if (!press(settings)) {
            problems += "The Settings row was not found on Health."
        } else {
            back()
        }
    }

    private fun press(text: String): Boolean {
        val node = device.wait(Until.findObject(By.pkg(SmokeDevice.APP_PACKAGE).text(text)), SCREEN_WAIT_MS)
            ?: return false
        node.click()
        device.waitForIdle()
        return true
    }

    private fun back() {
        device.pressBack()
        device.waitForIdle()
    }

    private fun appInFront(): Boolean =
        device.wait(Until.hasObject(By.pkg(SmokeDevice.APP_PACKAGE)), SCREEN_WAIT_MS) == true

    private companion object {
        const val APP_WAIT_MS = 15_000L
        const val SCREEN_WAIT_MS = 5_000L
        const val MS_PER_MINUTE = 60_000L
        const val MAX_ROUNDS = 10_000
        const val STATUS_LINK = "nightjar-mast://status"
        const val HEALTH_LINK = "nightjar-mast://health"
        val LINKS: List<Pair<String, String>> = listOf(
            "Status" to STATUS_LINK,
            "Protect" to "nightjar-mast://protect",
            "Health" to HEALTH_LINK,
            "Lockdown sheet" to "nightjar-mast://lockdown",
        )
    }
}
