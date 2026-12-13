package dev.nightjar.mast.hook.plugins.oplus.subsys

import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.HookTargetData
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.entry.HookScopeData
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.HookCommandRegistry
import dev.nightjar.mast.hook.payload.ipc.HookCommands
import dev.nightjar.mast.hook.payload.ipc.PolicySnapshots
import nightjar.contract.v1.PolicySnapshot

/**
 * Gives the app the cell bar and cell lock of OPLUS phones: the subsys command
 * ([SubsysCommandHandler]) in `com.oplus.subsys`, the only process that the subsys HAL accepts
 * as a client on the reference phone.
 *
 * It installs no hook and changes nothing at install. It only registers the command. A call runs
 * only when the app sends one.
 *
 * The class and method that give the radio of a slot change between firmware builds, so they are
 * data: the device profile item `radio_factory` of this plug-in lists `Class#method` names, best
 * first, and the app sends them in the policy entry ([HookTargetData]). The plug-in takes the first
 * name whose class is in the process and registers the command then (the names can arrive after
 * the install). Every name that is not in the process is reported as unresolved, so the manifest
 * shows the names that were tried. With none, the app gets "unsupported" and uses the band
 * preference fallback.
 */
@NjHook
class OplusSubsysPlugin internal constructor(
    private val registry: HookCommandRegistry,
    private val callerFor: (ClassLoader, String, String) -> SubsysRadioCaller,
    private val hasFactory: (ClassLoader, String) -> Boolean = { loader, name -> hasRadioFactory(loader, name) },
    private val registerPolicy: ((PolicySnapshot) -> Unit) -> Unit = { applier -> PolicySnapshots.register(applier) },
    private val armedFor: (DeviceInfo) -> Boolean = { device -> HookScopeData.current.armsHook(ID, device) },
    /**
     * Puts this plug-in in the channel manifest of the process. The app lists the hooks of a process
     * from that manifest: without it the app never sees this hook and reads every capability that it
     * serves as unresolved, although the command works.
     */
    private val attach: (String) -> Boolean = { id -> HookChannels.attach(id) },
) : HookPlugin {
    constructor() : this(HookCommands.registry, { loader, factory, method -> ReflectiveSubsysRadioCaller(loader, factory, method) })

    override val id: String = ID
    override val scope: HookScope = HookScope.OEM_SERVICE

    /**
     * The targets come from the device profile, which the app sends after the process links to it. This
     * plug-in installs nothing before that, so an empty install is not a fault. A target that the profile
     * names and the process lacks is still reported as unresolved when the profile arrives.
     */
    override val needsNoHook: Boolean = true

    private val data = HookTargetData(ID)

    /** The names of the last attempt, so a repeated snapshot with the same names does nothing. */
    private var lastNames: List<String>? = null

    private var registered = false

    /** Armed when a device profile of this phone's maker sends items for this plug-in ([HookScopeData]). */
    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = armedFor(device)

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        // The app lists this hook, and its health, only when it is in the channel manifest.
        attach(ID)
        // The applier only copies the names and queues the lookup: it runs on a binder thread.
        registerPolicy { snapshot ->
            data.apply(snapshot)
            sink.background { registerFromProfile(classLoader, sink) }
        }
    }

    /** Registers the command with the first factory name of the profile that is in the process. */
    private fun registerFromProfile(classLoader: ClassLoader, sink: HookSink) {
        val names = data.values(FACTORY_ITEM)
        synchronized(this) {
            if (registered || names == lastNames) return
            if (names.isEmpty() && !data.received) return
            lastNames = names
        }
        if (names.isEmpty()) {
            sink.markUnresolved("$ID.$FACTORY_ITEM", "the device profile names no radio factory")
            return
        }
        for (name in names) {
            val (className, methodName) = HookTargetData.parseTarget(name)
            if (methodName == null) {
                sink.markUnresolved(name, "not a Class#method name")
                continue
            }
            val present = try {
                hasFactory(classLoader, className)
            } catch (e: Exception) {
                false
            }
            if (!present) {
                sink.markUnresolved(name, "radio factory not found")
                continue
            }
            val caller = callerFor(classLoader, className, methodName)
            SubsysCommandHandler.register(registry) { caller }
            synchronized(this) { registered = true }
            sink.markActive(name)
            return
        }
    }

    internal companion object {
        const val ID: String = "oplus_subsys_radio"

        /** The device profile item with the `Class#method` names of the radio factory, best first. */
        const val FACTORY_ITEM: String = "radio_factory"

        /** True when [classLoader] has the class [name]. Never throws. */
        fun hasRadioFactory(classLoader: ClassLoader, name: String): Boolean = try {
            Class.forName(name, false, classLoader)
            true
        } catch (e: ClassNotFoundException) {
            false
        } catch (e: LinkageError) {
            false
        }
    }
}
