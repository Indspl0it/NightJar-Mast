package dev.nightjar.mast.app.wiring.rootbinder

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootHelperCommand
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootHelperLauncher
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootHelperProcess
import java.io.InputStream
import java.io.OutputStream

/**
 * Starts the root binder helper through the root shell of the bridge launcher, the only class that
 * may start a process. It starts one long-lived helper in stream mode
 * ([RootHelperCommand.streamScript]); the invoker keeps it and sends every call through it, so no
 * call starts a process. The helper ends when the app closes the pipe or dies, and the
 * invoker starts a new one for the next call. The script holds only the validated APK path, the
 * fixed `app_process` call and the main class.
 *
 * @param shell the duplex root shell of the bridge launcher.
 * @param apkPath the path of the installed APK, or null when it is not known.
 */
class ShellRootHelperLauncher(
    private val shell: BridgeLauncher.RootDuplexShell,
    private val apkPath: () -> String?,
) : RootHelperLauncher {
    override suspend fun start(): RootHelperProcess? {
        val path = apkPath() ?: return null
        val script = try {
            RootHelperCommand.streamScript(path)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val duplex = shell.openDuplex(script) ?: return null
        return StreamingHelperProcess(duplex)
    }
}

/** A [RootHelperProcess] on one long-lived root process of the bridge launcher. */
class StreamingHelperProcess(private val duplex: BridgeLauncher.RootDuplex) : RootHelperProcess {
    override val requests: OutputStream get() = duplex.input

    override val responses: InputStream get() = duplex.output

    override fun isAlive(): Boolean = duplex.isAlive()

    override fun destroy() = duplex.destroy()
}
