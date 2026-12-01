package dev.nightjar.mast.hook.core

import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method

/**
 * What a plug-in gets during [HookPlugin.install]. Every hook goes through [safeHook], so a
 * callback that throws can never reach the hooked process.
 */
interface HookSink {
    /** Id of the plug-in this sink belongs to. */
    val hookId: String

    /**
     * Finds a method declared on [className] or one of its superclasses. Parameter types are
     * `Class` objects or class names (`"int"`, `"java.lang.String"`, `"byte[]"`).
     * Returns null and marks the target unresolved when the class or method does not exist.
     */
    fun findMethod(className: String, methodName: String, vararg parameterTypes: Any): Method?

    /**
     * Like [findMethod], but looks the class up in [classLoader]. Use it for a class that the
     * process loads in a loader of its own (see [OemLoaderSource]).
     */
    fun findMethodIn(classLoader: ClassLoader, className: String, methodName: String, vararg parameterTypes: Any): Method? =
        when (val r = MemberResolver.findMethod(classLoader, className, methodName, parameterTypes)) {
            is MemberResolver.Resolution.Found -> r.value
            is MemberResolver.Resolution.Missing -> {
                markUnresolved("$className#$methodName", r.reason)
                null
            }
        }

    /** Finds a constructor of [className]. Returns null and marks the target unresolved when missing. */
    fun findConstructor(className: String, vararg parameterTypes: Any): Constructor<*>?

    /**
     * Hooks [target] through the isolation wrapper. Returns false, and marks the target
     * unresolved, when the target cannot be hooked.
     */
    fun safeHook(target: Member, callback: HookCallback): Boolean

    /**
     * Runs [work] on this hook's own single background thread. Use it for all work beyond a
     * field copy. Returns false when the work was dropped (hook off, or queue full).
     */
    fun background(work: () -> Unit): Boolean

    /** Marks a target unresolved that the plug-in resolved by its own means. */
    fun markUnresolved(target: String, reason: String)

    /**
     * Marks a target active that the plug-in set up by its own means, for example a command that
     * it registered when the device profile arrived. It counts like a hook in the manifest.
     */
    fun markActive(target: String) {}

    /**
     * Adds a [note] to a target that is hooked, for example "the radio HAL of this phone does not
     * send this indication". The target stays installed. The note shows in the manifest as its reason.
     */
    fun noteTarget(target: String, note: String) {}
}
