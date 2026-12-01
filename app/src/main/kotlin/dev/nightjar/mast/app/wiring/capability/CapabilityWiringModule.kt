package dev.nightjar.mast.app.wiring.capability

import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.health.BridgeConnection
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.DiagProbe
import dev.nightjar.mast.backend.bridgeclient.health.RootAccess
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Optional
import javax.inject.Qualifier
import javax.inject.Singleton

/** Marks the process-long scope of the capability wiring. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class CapabilityWiringScope

/**
 * The bridge parts that the capability wiring uses when the app binds them.
 *
 * The bridge client needs the session configuration. Until the app binds it and adds a [BridgeConnection] and a [DiagProbe] built on the bridge client, both are
 * absent. The wiring then still runs the root check and still marks the bridge capabilities
 * unavailable without root, but it never connects.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class BridgeLinkModule {
    @BindsOptionalOf
    abstract fun optionalBridgeConnection(): BridgeConnection

    @BindsOptionalOf
    abstract fun optionalDiagProbe(): DiagProbe
}

/** The capability registry of the app and the wiring from the bridge health into it. */
@Module
@InstallIn(SingletonComponent::class)
object CapabilityWiringModule {
    @Provides
    @Singleton
    fun capabilityRegistry(): CapabilityRegistry = CapabilityRegistry()

    @Provides
    @Singleton
    @CapabilityWiringScope
    fun wiringScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            NjLog.e(TAG, "A capability wiring job failed.", error)
        },
    )

    @Provides
    @Singleton
    fun rootAccess(): RootAccess = SuRootAccess(BridgeLauncher.SuShell(), Dispatchers.IO)

    @Provides
    @Singleton
    fun bridgeHealthMonitor(
        rootAccess: RootAccess,
        connection: Optional<BridgeConnection>,
        diagProbe: Optional<DiagProbe>,
        @CapabilityWiringScope scope: CoroutineScope,
    ): BridgeHealthMonitor = BridgeHealthMonitor(
        rootAccess = rootAccess,
        connection = connection.orElse(UnboundBridgeConnection),
        diagProbe = diagProbe.orElse(NO_DIAG_PROBE),
        scope = scope,
    )

    @Provides
    @Singleton
    fun bridgeHealthOverrides(registry: CapabilityRegistry): BridgeHealthOverrides = BridgeHealthOverrides(registry)

    @Provides
    @Singleton
    fun bridgeCapabilityWiring(
        monitor: BridgeHealthMonitor,
        overrides: BridgeHealthOverrides,
        @CapabilityWiringScope scope: CoroutineScope,
    ): BridgeCapabilityWiring = BridgeCapabilityWiring(
        monitor = monitor,
        overrides = overrides,
        scope = scope,
        onError = { error -> NjLog.e(TAG, "A capability registry update failed.", error) },
    )

    /** No probe: the DIAG presence stays unknown, which never reads as "no DIAG". */
    private val NO_DIAG_PROBE = DiagProbe { null }

    private const val TAG = "NightJarCapability"
}

/**
 * The connection when the app has no bridge client bound. It never connects: its health stays
 * unknown, so the monitor stays at "connecting" after a granted root check and no bridge capability
 * reads as available because of it.
 */
internal object UnboundBridgeConnection : BridgeConnection {
    private val state = MutableStateFlow(BridgeHealth.INITIAL)

    override val health: StateFlow<BridgeHealth> = state.asStateFlow()

    override fun start() = Unit

    override suspend fun stop() = Unit
}
