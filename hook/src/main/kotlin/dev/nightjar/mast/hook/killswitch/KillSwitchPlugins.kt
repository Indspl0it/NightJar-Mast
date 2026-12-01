package dev.nightjar.mast.hook.killswitch

import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookProcess
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.core.onSystemPropertiesChanged
import dev.nightjar.mast.hook.core.readSystemProperty
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.ControlListeners
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The kill switches of this process, started once.
 *
 * - The properties are read at once when the first kill switch plug-in installs, then again at
 *   each event: the system property change notice (root sends it after it sets a property) and
 *   each new app session. Nothing polls.
 * - App pushes over binder go to the merger at once, so they act well within 1 second.
 * - The isolation wrapper reads the joined switches on every callback. A switched-off hook is pure
 *   pass-through: the original method runs unchanged.
 *
 * JVM tests never load this object: they drive [KillSwitchMerger] and [KillSwitchPropertyWatcher]
 * with fakes.
 */
internal object KillSwitchProcess {
    private val started = AtomicBoolean(false)

    val merger: KillSwitchMerger by lazy { KillSwitchMerger(HookProcess.switches) }

    /** Starts the kill switches once per process. Never throws. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        try {
            ControlListeners.killSwitches = { allOff, ids -> merger.onApp(allOff, ids) }
            val runtime = HookProcess.runtime
            val watcher = KillSwitchPropertyWatcher(merger, ::readSystemProperty) { runtime.knownHookIds() }
            // Each plug-in that loads after this one reads its own property before it installs.
            runtime.onHookKnown = { id -> watcher.checkHook(id) }
            // The first read runs here, before the other plug-ins of this process install.
            watcher.poll()
            val executor = Executors.newSingleThreadExecutor { task ->
                Thread(task, "nj-hook-killswitch").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
            // The properties are read again on two events: the system property change notice, and
            // a new app session. An app push needs no read: it goes to the merger at once.
            val reread = { executor.execute { watcher.poll() } }
            onSystemPropertiesChanged { reread() }
            HookChannels.onSession { reread() }
        } catch (_: Throwable) {
            // Without the watcher, the app pushes still work through the default receiver.
            started.set(false)
        }
    }
}

/**
 * Shared body of the per-scope kill switch plug-ins. It hooks no method. Its class name sorts
 * before the payload and the hook plug-ins, so the generated index installs it first and the
 * properties are read before any other hook of the process is in place.
 */
abstract class KillSwitchPluginBase(final override val id: String, final override val scope: HookScope) : HookPlugin {
    final override val needsNoHook: Boolean = true

    final override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = true

    final override fun install(classLoader: ClassLoader, sink: HookSink) {
        KillSwitchProcess.start()
    }
}

@NjHook
class PhoneKillSwitchPlugin : KillSwitchPluginBase("kill_switch_phone", HookScope.PHONE)

@NjHook
class SystemKillSwitchPlugin : KillSwitchPluginBase("kill_switch_system", HookScope.SYSTEM)

@NjHook
class LpaKillSwitchPlugin : KillSwitchPluginBase("kill_switch_lpa", HookScope.LPA)

@NjHook
class QcrilTunnelKillSwitchPlugin : KillSwitchPluginBase("kill_switch_qcril_tunnel", HookScope.QCRIL_TUNNEL)

@NjHook
class SubsysKillSwitchPlugin : KillSwitchPluginBase("kill_switch_subsys", HookScope.OEM_SERVICE)
