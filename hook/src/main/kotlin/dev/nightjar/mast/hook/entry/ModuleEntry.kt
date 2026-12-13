package dev.nightjar.mast.hook.entry

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import dev.nightjar.mast.hook.host.HookFramework

/**
 * LSPosed entry point, named in `assets/xposed_init`. LSPosed creates it with the no-argument
 * constructor in every scoped process.
 *
 * It only routes: [IndexLauncher] hands a scoped process to the generated plug-in index.
 */
class ModuleEntry internal constructor(
    private val dispatcher: ScopedLoadDispatcher,
) : IXposedHookLoadPackage {

    constructor() : this(
        ScopedLoadDispatcher(
            IndexLauncher(::logToXposed),
            ::logToXposed,
            onSelf = { appClassLoader -> HookFramework.markIn(appClassLoader) },
        ),
    )

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        dispatcher.onLoad(lpparam.packageName, lpparam.processName, lpparam.classLoader)
    }
}

private fun logToXposed(message: String) {
    try {
        XposedBridge.log(message)
    } catch (_: Throwable) {
        // Logging is best effort.
    }
}
