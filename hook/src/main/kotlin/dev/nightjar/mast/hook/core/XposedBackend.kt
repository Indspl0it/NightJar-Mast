package dev.nightjar.mast.hook.core

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Member

/**
 * Installs wrapped callbacks with Xposed. The adapter forwards each call to [SafeHook], which
 * never throws, so Xposed always runs the original method unless a committed change says not to.
 *
 * JVM tests never load this class: the Xposed stubs are compile-only.
 */
internal class XposedBackend : HookBackend {
    override fun install(target: Member, hook: SafeHook) {
        XposedBridge.hookMethod(target, Adapter(hook))
    }

    private class Adapter(private val hook: SafeHook) : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            hook.before(XposedFrame(param))
        }

        override fun afterHookedMethod(param: MethodHookParam) {
            hook.after(XposedFrame(param))
        }
    }

    private class XposedFrame(private val param: XC_MethodHook.MethodHookParam) : HookFrame {
        override val method: Member get() = param.method
        override val thisObject: Any? get() = param.thisObject
        // Xposed passes an Object[]; it is null only for broken callers, so treat that as no arguments.
        @Suppress("UNCHECKED_CAST")
        override val args: Array<Any?> get() = (param.args as Array<Any?>?) ?: EMPTY
        override val result: Any? get() = param.result
        override val throwable: Throwable? get() = param.throwable

        override fun setResult(value: Any?) {
            param.result = value
        }

        override fun setArg(index: Int, value: Any?) {
            args[index] = value
        }
    }

    private companion object {
        val EMPTY: Array<Any?> = emptyArray()
    }
}
