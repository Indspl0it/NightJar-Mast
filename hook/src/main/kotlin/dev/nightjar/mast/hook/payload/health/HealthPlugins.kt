package dev.nightjar.mast.hook.payload.health

import android.os.Build
import android.os.SystemClock
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookProcess
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.HostContext
import dev.nightjar.mast.hook.payload.ipc.SendResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts the manifest reporter of this process once. The health plug-in of each scope calls
 * [start] when it installs, so every hooked process reports its manifest. It hooks no method.
 * The reporter runs on events only: a new report, a kill switch change and a new app session.
 *
 * JVM tests never load this object: they drive a [HookManifestReporter] with fakes.
 */
internal object HealthReporting {
    private val started = AtomicBoolean(false)

    /** Starts the reporter once per process and wires its events. Never throws. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        try {
            val reporter = HookManifestReporter(
                drain = HookProcess.reports::drain,
                isKilled = HookProcess.switches::isOff,
                identity = {
                    ProcessIdentity(HostContext.processName(), Build.VERSION.SDK_INT, Build.MANUFACTURER.orEmpty())
                },
                send = { event ->
                    when (HookChannels.send(event)) {
                        SendResult.QUEUED, SendResult.QUEUED_DROPPED_OLDEST -> true
                        else -> false
                    }
                },
                elapsedNanos = SystemClock::elapsedRealtimeNanos,
                wallMillis = System::currentTimeMillis,
                // Each new app session gets the full manifest at once.
                connections = HookChannels::connections,
            )
            val executor = Executors.newSingleThreadExecutor { task ->
                Thread(task, "nj-hook-health").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
            // Many events can come close together. One queued run sends the newest state.
            val queued = AtomicBoolean(false)
            val request = {
                if (queued.compareAndSet(false, true)) {
                    try {
                        executor.execute {
                            queued.set(false)
                            reporter.reportNow()
                        }
                    } catch (_: Throwable) {
                        queued.set(false)
                    }
                }
            }
            // The events: a new hook report, a kill switch change and a new app session.
            HookProcess.reports.onReport = request
            HookProcess.switches.onChange = request
            HookChannels.onSession(request)
            // The buffer dropped events and is empty again: the manifest may be lost, send it again.
            HookChannels.onDrained {
                reporter.markResend()
                request()
            }
            // The reports of the plug-ins that installed before this point.
            request()
        } catch (_: Throwable) {
            // Without the reporter Health shows the app-side timeout. The hooks keep working.
            started.set(false)
        }
    }
}

/** Shared body of the per-scope health plug-ins. */
abstract class HealthPluginBase(final override val id: String, final override val scope: HookScope) : HookPlugin {
    final override val needsNoHook: Boolean = true

    final override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = true

    final override fun install(classLoader: ClassLoader, sink: HookSink) {
        // Attaching starts the channel and puts this plug-in in the channel manifest.
        HookChannels.attach(id)
        HealthReporting.start()
    }
}

@NjHook
class PhoneHealthPlugin : HealthPluginBase("hook_health_phone", HookScope.PHONE)

@NjHook
class SystemHealthPlugin : HealthPluginBase("hook_health_system", HookScope.SYSTEM)

@NjHook
class LpaHealthPlugin : HealthPluginBase("hook_health_lpa", HookScope.LPA)

/**
 * The health plug-in of the message tunnel scope. It hooks no method, so the tunnel caller audit
 * stays the only hook in that process, but the process reports its manifest like every other
 * hooked process.
 */
@NjHook
class QcrilTunnelHealthPlugin : HealthPluginBase("hook_health_qcril_tunnel", HookScope.QCRIL_TUNNEL)

/** The health plug-in of the OPLUS subsystem scope. It also starts the channel that carries the subsys command. */
@NjHook
class SubsysHealthPlugin : HealthPluginBase("hook_health_subsys", HookScope.OEM_SERVICE)
