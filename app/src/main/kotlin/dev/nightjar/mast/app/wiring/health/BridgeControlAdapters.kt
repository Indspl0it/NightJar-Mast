package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.bridge.watchdog.BridgeWatchdog
import dev.nightjar.mast.bridge.watchdog.WatchdogStatus
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.control.BridgeState
import dev.nightjar.mast.ui.health.state.noroot.HealthRootSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Singleton

/**
 * The bridge control of the Health screen, on top of the bridge watchdog and the bridge client.
 *
 * - [state] comes from the bridge availability.
 * - [start] starts the watchdog and connects now.
 * - [stop] stops the watchdog and closes the connection. The bridge itself restores its modem log
 *   mask when the session ends, so the radio stays untouched.
 * - [restart] is the manual restart of the watchdog. It starts at once, with no wait.
 */
class WatchdogBridgeControl(
    availability: StateFlow<BridgeAvailability>,
    private val status: () -> WatchdogStatus?,
    private val startWatchdog: () -> Unit,
    private val stopWatchdog: () -> Unit,
    private val manualRestart: () -> Unit,
    private val connect: () -> Unit,
    private val disconnect: suspend () -> Unit,
    scope: CoroutineScope,
) : BridgeControl {

    override val state: StateFlow<BridgeState> = availability
        .map { stateOf(it, status()) }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, stateOf(availability.value, status()))

    override suspend fun start() {
        startWatchdog()
        connect()
    }

    override suspend fun stop() {
        stopWatchdog()
        disconnect()
    }

    override suspend fun restart() {
        manualRestart()
        connect()
    }

    companion object {
        /** The control state of [availability]. A live session wins over an old crash count. */
        fun stateOf(availability: BridgeAvailability, status: WatchdogStatus?): BridgeState = when {
            availability.state == BridgeAvailabilityState.NO_ROOT -> BridgeState.UNAVAILABLE
            availability.bridgeUp -> BridgeState.RUNNING
            else -> when (availability.state) {
                BridgeAvailabilityState.DOWN, BridgeAvailabilityState.REFUSED -> BridgeState.FAILED
                BridgeAvailabilityState.STOPPED -> BridgeState.STOPPED
                else -> BridgeState.STARTING
            }
        }
    }
}

/** Root is missing when the root check says denied or absent. Unknown or not checked is not missing. */
class BridgeRootSource(availability: Flow<BridgeAvailability>) : HealthRootSource {
    override val rootMissing: Flow<Boolean> = availability
        .map { it.rootCheck == RootCheck.DENIED || it.rootCheck == RootCheck.ABSENT }
        .distinctUntilChanged()
}

/** Binds the Health bridge controls to the real bridge. */
@Module
@InstallIn(SingletonComponent::class)
object BridgeControlWiringModule {

    @Provides
    @Singleton
    fun bridgeControl(
        monitor: BridgeHealthMonitor,
        watchdog: BridgeWatchdog,
        client: BridgeClient,
        @AppStartScope scope: CoroutineScope,
    ): BridgeControl = WatchdogBridgeControl(
        availability = monitor.availability,
        status = { watchdog.state.status },
        startWatchdog = watchdog::start,
        stopWatchdog = watchdog::stop,
        manualRestart = watchdog::manualRestart,
        connect = {
            client.start()
            client.reconnectNow()
        },
        disconnect = client::stop,
        scope = scope,
    )

    @Provides
    @Singleton
    fun healthRootSource(monitor: BridgeHealthMonitor): HealthRootSource = BridgeRootSource(monitor.availability)
}
