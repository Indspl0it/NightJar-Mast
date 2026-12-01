package dev.nightjar.mast.hook.core

import android.os.Build
import de.robv.android.xposed.XposedBridge

/**
 * The single [HookRuntime] of a hooked process, wired to Xposed. The generated plug-in index calls
 * [start]. The kill-switch reader and the app connection use [switches] and
 * [reports].
 *
 * JVM tests never load this object: they build a [HookRuntime] with fakes.
 */
object HookProcess {
    /** Reports wait here until the app connection drains them. */
    val reports: HookReportBuffer = HookReportBuffer(log = ::logToXposed)

    val switches: HookSwitches = HookSwitches()

    val runtime: HookRuntime by lazy {
        HookRuntime(
            backend = XposedBackend(),
            reporter = reports,
            device = currentDevice(),
            apiLevel = Build.VERSION.SDK_INT,
            switches = switches,
        )
    }

    /** Entry point for the generated index. Never throws. */
    fun start(packageName: String, classLoader: ClassLoader, entries: List<HookPluginEntry>) {
        try {
            runtime.start(packageName, classLoader, entries)
        } catch (t: Throwable) {
            logToXposed("NightJar hook: start failed in $packageName (${t.javaClass.simpleName})")
        }
    }

    private fun currentDevice(): DeviceInfo = DeviceInfo(
        manufacturer = Build.MANUFACTURER.orEmpty(),
        brand = Build.BRAND.orEmpty(),
        model = Build.MODEL.orEmpty(),
        device = Build.DEVICE.orEmpty(),
    )
}

private fun logToXposed(message: String) {
    try {
        XposedBridge.log(message)
    } catch (_: Throwable) {
        // Logging is best effort.
    }
}
