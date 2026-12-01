package dev.nightjar.mast.hook.entry

/**
 * Starts the hook plug-ins for one scoped process. The plug-in loader implements this; the entry
 * only decides whether the process is in scope.
 */
fun interface ScopedProcessLauncher {
    fun launch(scope: HookScope, packageName: String, classLoader: ClassLoader)
}

/**
 * Decides what happens when a package loads. It holds no Xposed types, so JVM tests run it
 * without the stubs.
 *
 * It never throws: a failure here must not reach the telephony process.
 */
class ScopedLoadDispatcher(
    private val launcher: ScopedProcessLauncher,
    private val log: (String) -> Unit,
) {
    /** Returns true when the process is in scope and the launcher ran without error. */
    fun onLoad(packageName: String?, processName: String?, classLoader: ClassLoader?): Boolean {
        val scope = HookScope.forProcess(packageName, processName) ?: return false
        if (packageName == null || classLoader == null) return false
        return try {
            launcher.launch(scope, packageName, classLoader)
            true
        } catch (t: Throwable) {
            // Catch Error too: nothing may escape into the hooked process.
            log("NightJar Mast: hook start failed in $packageName (${t.javaClass.simpleName})")
            false
        }
    }
}
