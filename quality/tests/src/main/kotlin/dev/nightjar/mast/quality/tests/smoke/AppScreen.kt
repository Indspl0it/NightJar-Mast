package dev.nightjar.mast.quality.tests.smoke

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until

/**
 * Reads the app's screen through UI Automator. It finds texts and opens rows, and it never
 * presses an action that changes the phone: [open] refuses the restore button text.
 */
internal class AppScreen(private val args: SmokeArgs) {
    private val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    /** Waits until the app's window is in front. */
    fun awaitApp(timeoutMs: Long): Boolean =
        device.wait(Until.hasObject(By.pkg(SmokeDevice.APP_PACKAGE)), timeoutMs) == true

    /**
     * Finds the text of [key] on the app screen within [timeoutMs]. When it is not in view, it
     * scrolls the first scrollable list down once to look for it. Returns null when not found.
     */
    fun find(key: String, timeoutMs: Long): UiObject2? {
        val text = args.text(key)
        device.wait(Until.findObject(selector(text)), timeoutMs)?.let { return it }
        val list = device.findObject(By.pkg(SmokeDevice.APP_PACKAGE).scrollable(true)) ?: return null
        return try {
            list.scrollUntil(Direction.DOWN, Until.findObject(selector(text)))
        } catch (_: RuntimeException) {
            // The list went away while it scrolled: the screen changed.
            null
        }
    }

    /** True when the text of [key] is in view now, without waiting or scrolling. */
    fun showsNow(key: String): Boolean = device.hasObject(selector(args.text(key)))

    /** Waits up to [timeoutMs] for the first of [keys] in view. Returns that key, or null. */
    fun firstOf(keys: List<String>, timeoutMs: Long): String? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            keys.firstOrNull(::showsNow)?.let { return it }
            if (SystemClock.elapsedRealtime() >= deadline) return null
            SystemClock.sleep(POLL_MS)
        }
    }

    /**
     * Opens the row or link with the text of [key]. Refuses the Restore everything row: its sheet
     * restores at once, and the suite must never start a restore. Returns false when not found.
     */
    fun open(key: String, timeoutMs: Long): Boolean {
        require(key != RESTORE_ROW_KEY) { "The smoke suite never opens Restore everything" }
        val node = find(key, timeoutMs) ?: return false
        val forbidden = args.text(RESTORE_ROW_KEY)
        check(node.text?.trim() != forbidden) { "Refused to open Restore everything" }
        node.click()
        device.waitForIdle()
        return true
    }

    /** Leaves the current screen or sheet without pressing any of its actions. */
    fun back() {
        device.pressBack()
        device.waitForIdle()
    }

    private fun selector(text: String) = By.pkg(SmokeDevice.APP_PACKAGE).textContains(text)

    private companion object {
        const val POLL_MS = 500L
        const val RESTORE_ROW_KEY = "health_restore"
    }
}
