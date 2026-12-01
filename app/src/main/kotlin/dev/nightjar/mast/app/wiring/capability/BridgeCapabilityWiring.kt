package dev.nightjar.mast.app.wiring.capability

import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects the bridge health monitor to the capability registry for the life of the process.
 *
 * [start] starts the monitor (root check, then the bridge connection) and applies every
 * availability value to the registry through [BridgeHealthOverrides]. When root is granted later,
 * [onForeground] checks root again, so the capabilities come back without an app restart.
 *
 * @param onError receives an error of one registry update. The next value is still applied.
 */
class BridgeCapabilityWiring(
    private val monitor: BridgeHealthMonitor,
    private val overrides: BridgeHealthOverrides,
    private val scope: CoroutineScope,
    private val onError: (Throwable) -> Unit = {},
) {
    private val started = AtomicBoolean(false)
    private val recheckLock = Any()
    private var recheckJob: Job? = null

    /** The bridge availability that the registry follows. */
    val availability: StateFlow<BridgeAvailability>
        get() = monitor.availability

    /** Starts the monitor and the registry updates. A second call does nothing. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            monitor.availability.collect { value ->
                try {
                    overrides.apply(value)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    onError(e)
                }
            }
        }
        monitor.start()
    }

    /**
     * The app came to the foreground. When the last root check found no root, checks root again.
     * A check that still runs is not started twice. Returns true when a check was started.
     */
    fun onForeground(): Boolean {
        if (!started.get()) return false
        if (monitor.availability.value.state != BridgeAvailabilityState.NO_ROOT) return false
        synchronized(recheckLock) {
            if (recheckJob?.isActive == true) return false
            recheckJob = scope.launch { monitor.recheckRoot() }
        }
        return true
    }
}
