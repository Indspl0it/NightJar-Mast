package dev.nightjar.mast.quality.tests.smoke

import dev.nightjar.mast.quality.tests.security.DeviceShell

/**
 * Read-only device queries of the smoke suite, through the shell UID. Nothing here changes a
 * setting, the radio or a file. The only state change is that the app comes to the front.
 */
internal object SmokeDevice {
    /** The app package. */
    const val APP_PACKAGE: String = "dev.nightjar.mast"

    /** The app's launcher activity. */
    const val APP_ACTIVITY: String = "$APP_PACKAGE/.app.MainActivity"

    /** Process name of the bridge: the file name of the installed bridge binary. */
    const val BRIDGE_PROCESS: String = "nightjar-bridge"

    private const val VIEW_ACTION = "android.intent.action.VIEW"
    private val LINK_PATTERN = Regex("nightjar-mast://[a-z]+(/[A-Za-z0-9._-]+)?")

    /** Process IDs of [name], empty when it does not run. */
    fun pidsOf(name: String): Set<Int> =
        DeviceShell.run("pidof $name").trim().split(' ').mapNotNull { it.trim().toIntOrNull() }.toSet()

    /** Starts the app's launcher activity and waits for it. */
    fun startApp() {
        DeviceShell.run("am start -W -n $APP_ACTIVITY")
    }

    /** Opens a deep link of the app in the app's activity. Only links of the app's own scheme. */
    fun openLink(link: String) {
        require(LINK_PATTERN.matches(link)) { "Not an app link: $link" }
        DeviceShell.run("am start -W -a $VIEW_ACTION -d $link -n $APP_ACTIVITY")
    }

    /** A mark of the device clock for [crashLinesSince]. Null when the clock could not be read. */
    fun clockMark(): String? = DeviceShell.epochMark()

    /**
     * Lines of the crash log since [mark] that name the app or the bridge. The crash log holds
     * Java crashes and native crash summaries.
     */
    fun crashLinesSince(mark: String): List<String> =
        DeviceShell.run("logcat -b crash -d -v brief -T $mark")
            .lineSequence()
            .filter { it.contains(APP_PACKAGE) || it.contains(BRIDGE_PROCESS) }
            .take(MAX_CRASH_LINES)
            .toList()

    private const val MAX_CRASH_LINES = 50
}
