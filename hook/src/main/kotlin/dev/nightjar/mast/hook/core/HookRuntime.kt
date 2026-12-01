package dev.nightjar.mast.hook.core

import dev.nightjar.mast.hook.entry.HookScope
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Installs a wrapped callback on a real method. Production uses Xposed; tests use a fake. */
fun interface HookBackend {
    fun install(target: Member, hook: SafeHook)
}

/**
 * Loads plug-ins into one process and owns their runtime state.
 *
 * [start] never throws. It instantiates only plug-ins whose scope holds the loading package and
 * whose [HookPlugin.matches] is true, gives each one a sink, and reports the outcome.
 */
class HookRuntime(
    private val backend: HookBackend,
    private val reporter: HookReporter,
    private val device: DeviceInfo,
    private val apiLevel: Int,
    val switches: HookSwitches = HookSwitches(),
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private companion object {
        const val NO_HOOK_REASON = "no hook was installed and no target was named"
    }

    private val states = ConcurrentHashMap<String, HookState>()
    private val startedPackages = ConcurrentHashMap.newKeySet<String>()
    private val runners = ConcurrentHashMap<String, BackgroundRunner>()

    /** The state of a loaded plug-in, or null when no plug-in with [hookId] loaded. */
    fun stateOf(hookId: String): HookState? = states[hookId]

    /** The ids of the plug-ins that loaded in this process so far. */
    fun knownHookIds(): Set<String> = states.keys.toSet()

    /**
     * Called with the id of each plug-in that matches this device, before it installs. The kill
     * switches use it to read the property of that hook. A failing callback never stops a plug-in.
     */
    @Volatile
    var onHookKnown: ((String) -> Unit)? = null

    /**
     * Starts the plug-ins for [packageName]. A second call for the same package in this process
     * does nothing, because LSPosed can report one package more than once.
     */
    fun start(packageName: String, classLoader: ClassLoader, entries: List<HookPluginEntry>) {
        try {
            val scope = HookScope.entries.firstOrNull { packageName in it.packages } ?: return
            if (!startedPackages.add(packageName)) return
            val seen = HashSet<String>()
            for (entry in entries) startOne(entry, scope, classLoader, seen)
        } catch (t: Throwable) {
            safeReport(HookReport.Skipped(packageName, "start failed: ${t.javaClass.simpleName}"))
        }
    }

    private fun startOne(entry: HookPluginEntry, scope: HookScope, classLoader: ClassLoader, seen: MutableSet<String>) {
        val plugin = try {
            entry.create()
        } catch (t: Throwable) {
            safeReport(HookReport.Skipped(entry.className, "create failed: ${t.javaClass.simpleName}"))
            return
        }
        val id: String
        val pluginScope: HookScope
        val matches: Boolean
        try {
            id = plugin.id
            pluginScope = plugin.scope
            if (pluginScope != scope) return
            if (!HookPlugin.ID_PATTERN.matches(id)) {
                safeReport(HookReport.Skipped(entry.className, "invalid id"))
                return
            }
            if (!seen.add(id)) {
                safeReport(HookReport.Skipped(id, "duplicate id"))
                return
            }
            matches = plugin.matches(device, apiLevel)
        } catch (t: Throwable) {
            safeReport(HookReport.Skipped(entry.className, "check failed: ${t.javaClass.simpleName}"))
            return
        }
        if (!matches) return
        val state = states.getOrPut(id) { HookState(id) }
        try {
            onHookKnown?.invoke(id)
        } catch (_: Throwable) {
            // The kill switches read again at the next event.
        }
        if (state.disabled) return
        val sink = RuntimeSink(state, classLoader)
        try {
            plugin.install(classLoader, sink)
        } catch (t: Throwable) {
            onFailure(state, "install", t)
        }
        // A plug-in that hooked nothing and named no missing target did nothing. Say so.
        if (!plugin.needsNoHookSafe() && state.hookCount == 0 && state.unresolvedCount == 0) {
            unresolved(state, HookReport.NO_HOOK_TARGET, NO_HOOK_REASON)
        }
        safeReport(HookReport.Installed(id, state.hookCount, state.unresolvedCount))
    }

    private fun HookPlugin.needsNoHookSafe(): Boolean = try {
        needsNoHook
    } catch (_: Throwable) {
        false
    }

    /** True when the hook's callbacks may run: not self-disabled and not switched off. */
    internal fun isActive(state: HookState): Boolean = !state.disabled && !switches.isOff(state.hookId)

    /** Counts a failure, reports it, and disables the hook for the process lifetime. Never throws. */
    internal fun onFailure(state: HookState, where: String, error: Throwable) {
        try {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            val name = error.javaClass.simpleName.ifEmpty { "Throwable" }
            val outcome = state.recordFailure(name)
            safeReport(HookReport.Failed(state.hookId, where, name, outcome.failures))
            if (outcome.disabledNow) {
                safeReport(HookReport.Disabled(state.hookId, state.disabledReason.orEmpty()))
            }
        } catch (_: Throwable) {
            // Failure handling must never throw into the hooked process.
        }
    }

    private fun safeReport(report: HookReport) {
        try {
            reporter.report(report)
        } catch (_: Throwable) {
            // A broken reporter must not break the hook.
        }
    }

    private fun unresolved(state: HookState, target: String, reason: String) {
        state.onUnresolved()
        safeReport(HookReport.Unresolved(state.hookId, target, reason))
    }

    private inner class RuntimeSink(
        private val state: HookState,
        private val classLoader: ClassLoader,
    ) : HookSink {
        override val hookId: String get() = state.hookId

        override fun findMethod(className: String, methodName: String, vararg parameterTypes: Any): Method? =
            when (val r = MemberResolver.findMethod(classLoader, className, methodName, parameterTypes)) {
                is MemberResolver.Resolution.Found -> r.value
                is MemberResolver.Resolution.Missing -> {
                    unresolved(state, "$className#$methodName", r.reason)
                    null
                }
            }

        override fun findConstructor(className: String, vararg parameterTypes: Any): Constructor<*>? =
            when (val r = MemberResolver.findConstructor(classLoader, className, parameterTypes)) {
                is MemberResolver.Resolution.Found -> r.value
                is MemberResolver.Resolution.Missing -> {
                    unresolved(state, "$className#<init>", r.reason)
                    null
                }
            }

        override fun safeHook(target: Member, callback: HookCallback): Boolean {
            val label = "${target.declaringClass.name}#${target.name}"
            if (target !is Method && target !is Constructor<*>) {
                unresolved(state, label, "not a method or constructor")
                return false
            }
            if (Modifier.isAbstract(target.modifiers)) {
                unresolved(state, label, "abstract method")
                return false
            }
            return try {
                backend.install(target, SafeHook(this@HookRuntime, state, callback))
                state.onInstalled()
                safeReport(HookReport.Hooked(state.hookId, label))
                true
            } catch (t: Throwable) {
                unresolved(state, label, "install failed: ${t.javaClass.simpleName}")
                false
            }
        }

        override fun background(work: () -> Unit): Boolean {
            if (!isActive(state)) return false
            val runner = runners.getOrPut(state.hookId) { BackgroundRunner(state.hookId) }
            val queued = runner.submit {
                if (!isActive(state)) return@submit
                try {
                    work()
                } catch (t: Throwable) {
                    onFailure(state, "background", t)
                }
            }
            if (!queued) {
                val total = state.onBackgroundDropped()
                // Report at 1, 2, 4, 8, ... so a full queue cannot flood the reports.
                if ((total and (total - 1)) == 0L) safeReport(HookReport.BackgroundDropped(state.hookId, total))
            }
            return queued
        }

        override fun markUnresolved(target: String, reason: String) {
            unresolved(state, target, reason)
        }

        override fun markActive(target: String) {
            state.onInstalled()
            safeReport(HookReport.Hooked(state.hookId, target))
        }

        override fun noteTarget(target: String, note: String) {
            safeReport(HookReport.Hooked(state.hookId, target, note))
        }
    }
}
