package dev.nightjar.mast.hook.payload.ipc

import android.app.Instrumentation
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import java.lang.reflect.Method

/**
 * Tells the channel when its process can reach the app. The channel has no timer, so each process
 * needs an event that says "now the services and the context exist":
 * - The system server: LSPosed loads the module in `startBootstrapServices`, before the activity
 *   and package services are published. A bind then fails. `ActivityManagerService.systemReady`
 *   runs after every core service is published, and that is the event.
 * - Every other process (the phone, the SIM and eSIM services, the receivers): the Application does
 *   not exist when the module loads. `Instrumentation.callApplicationOnCreate` runs right after
 *   it is made, and that is the event. Without it a quiet process connects only at its next send.
 *
 * It is a normal hook plug-in, so the callback runs inside the shared isolation wrapper like every
 * other hook, and the kill switches and health reports cover it. It never attaches the channel
 * itself: the channel exists only when another plug-in attached, and this plug-in only tells it
 * that the app may be reachable now.
 *
 * One plug-in object exists per scope, because a plug-in has one scope. A process loads only the
 * object of its own scope.
 */
internal open class ProcessReadyPlugin(
    override val scope: HookScope,
    private val ready: () -> Unit = { HookChannels.availableNow() },
) : HookPlugin {
    override val id: String = ID

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = true

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        val targets = if (scope == HookScope.SYSTEM) systemReadyMethods(classLoader) else applicationCreatedMethods()
        val label = if (scope == HookScope.SYSTEM) SYSTEM_READY_TARGET else APPLICATION_CREATED_TARGET
        if (targets.isEmpty()) {
            sink.markUnresolved(label, "method not found")
            return
        }
        val callback = ReadyCallback(ready)
        for (target in targets) sink.safeHook(target, callback)
    }

    private fun systemReadyMethods(classLoader: ClassLoader): List<Method> = try {
        Class.forName(ACTIVITY_MANAGER_SERVICE, false, classLoader).declaredMethods.filter { it.name == SYSTEM_READY }
    } catch (_: ClassNotFoundException) {
        emptyList()
    } catch (_: LinkageError) {
        emptyList()
    }

    private fun applicationCreatedMethods(): List<Method> =
        Instrumentation::class.java.declaredMethods.filter { it.name == CALL_APPLICATION_ON_CREATE }

    /** Runs after the hooked method. The channel binds once on its own thread. */
    private class ReadyCallback(private val ready: () -> Unit) : HookCallback {
        override fun after(call: HookCall) = ready()
    }

    companion object {
        /** The hook id of the plug-in. Every scope uses it, because a process loads only one. */
        const val ID: String = "process_ready"

        private const val ACTIVITY_MANAGER_SERVICE = "com.android.server.am.ActivityManagerService"
        private const val SYSTEM_READY = "systemReady"
        private const val CALL_APPLICATION_ON_CREATE = "callApplicationOnCreate"
        private const val SYSTEM_READY_TARGET = "$ACTIVITY_MANAGER_SERVICE#$SYSTEM_READY"
        private const val APPLICATION_CREATED_TARGET = "android.app.Instrumentation#$CALL_APPLICATION_ON_CREATE"
    }
}

/** The ready event of the system server. */
@NjHook
internal object SystemProcessReady : ProcessReadyPlugin(HookScope.SYSTEM)

/** The ready event of the phone process. */
@NjHook
internal object PhoneProcessReady : ProcessReadyPlugin(HookScope.PHONE)

/** The ready event of the eSIM service process. */
@NjHook
internal object LpaProcessReady : ProcessReadyPlugin(HookScope.LPA)

/** The ready event of the Qualcomm tunnel process. */
@NjHook
internal object QcrilTunnelProcessReady : ProcessReadyPlugin(HookScope.QCRIL_TUNNEL)

/** The ready event of the OEM subsystem process. */
@NjHook
internal object SubsysProcessReady : ProcessReadyPlugin(HookScope.OEM_SERVICE)
