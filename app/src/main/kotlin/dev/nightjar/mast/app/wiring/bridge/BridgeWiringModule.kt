package dev.nightjar.mast.app.wiring.bridge

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.bringup.awaitOpen
import dev.nightjar.mast.app.wiring.capability.CapabilityWiringScope
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.health.BridgeConnection
import dev.nightjar.mast.backend.bridgeclient.health.CachingDiagProbe
import dev.nightjar.mast.backend.bridgeclient.health.DiagProbe
import dev.nightjar.mast.backend.bridgeclient.health.asBridgeConnection
import dev.nightjar.mast.backend.bridgeclient.health.diagProbeOf
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeSessionConfigSource
import dev.nightjar.mast.bridge.watchdog.BridgeStartGate
import dev.nightjar.mast.bridge.watchdog.BridgeWatchdog
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The optional inputs of the bridge session values.
 *
 * - [SaltProvider]: the store module binds it. Until then the client does not connect.
 * - [BridgeMaskSetSource]: [AppliedMaskSetWiringModule] binds it, with the set that the user applied in
 *   the Research log mask editor. When none is applied, [BridgeMaskSelection.DEFAULT] (the standard
 *   set) applies: it is the set that the app wants anyway, so a reconnect does not restart the bridge
 *   logger.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class BridgeSessionInputsModule {
    @BindsOptionalOf
    abstract fun optionalSaltProvider(): SaltProvider

    @BindsOptionalOf
    abstract fun optionalMaskSetSource(): BridgeMaskSetSource
}

/**
 * The production binding of [BridgeMaskSetSource]: the mask set that the Research log mask editor
 * applied, kept in a private preferences file so it survives a restart. The same [AppliedMaskSets]
 * receives the editor's apply and put-back (see `ResearchToolsWiringModule`).
 */
@Module
@InstallIn(SingletonComponent::class)
object AppliedMaskSetWiringModule {
    @Provides
    @Singleton
    fun appliedMaskSetStore(@ApplicationContext context: Context): AppliedMaskSetStore =
        SharedPreferencesAppliedMaskSetStore { context.getSharedPreferences(SharedPreferencesAppliedMaskSetStore.FILE, Context.MODE_PRIVATE) }

    @Provides
    @Singleton
    fun appliedMaskSets(store: AppliedMaskSetStore): AppliedMaskSets = AppliedMaskSets(store)

    @Provides
    @Singleton
    fun bridgeMaskSetSource(applied: AppliedMaskSets): BridgeMaskSetSource = applied
}

/**
 * Binds the bridge client inputs and its views:
 * - [BridgeSessionConfigSource] for the bridge client module,
 * - [BridgeConnection] (the client as a connection) and [DiagProbe] (the probe command), which the
 *   capability wiring takes as optional bindings. The probe is shared and kept per bridge session
 *   and modem run ([CachingDiagProbe]), so callers that ask often do not run it in a loop.
 */
@Module
@InstallIn(SingletonComponent::class)
object BridgeWiringModule {
    private const val TAG = "NightJarBridge"

    @Provides
    @Singleton
    fun bundledProfileSource(@ApplicationContext context: Context): BundledProfileSource {
        val bundled = AssetBundledProfileSource(AndroidAssetProfileSource(context.assets))
        // An asset read can throw a checked exception. Log it and report "no profile", so the
        // bridge client shows why the session is not ready.
        return BundledProfileSource {
            try {
                bundled.current()
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The bundled device profile cannot be read.", e)
                null
            }
        }
    }

    @Provides
    @Singleton
    fun bridgeSessionConfigSource(
        @ApplicationContext context: Context,
        profiles: BundledProfileSource,
        salt: Optional<SaltProvider>,
        maskSet: Optional<BridgeMaskSetSource>,
        startGate: BridgeStartGate,
        // A provider: the watchdog needs the launcher, which needs the client, which needs this.
        watchdog: Provider<BridgeWatchdog>,
    ): BridgeSessionConfigSource {
        val source = AppBridgeSessionConfigSource(
            profiles = profiles,
            salt = salt.orElse(null),
            identity = { AppSigningPin.identity(context) },
            maskSet = maskSet.orElse(BridgeMaskSetSource { BridgeMaskSelection.DEFAULT }),
            ioDispatcher = Dispatchers.IO,
            log = BridgeConfigLog { reason -> NjLog.i(TAG, "The bridge session is not ready: $reason") },
        )
        // The bridge client turns a failure into "config unavailable" and drops the cause, so
        // log the cause here before the client sees it.
        return BridgeSessionConfigSource {
            // The first connection of this process waits until the start-up check of the bridge
            // binary has ended: a changed bridge is replaced before any client connects to it.
            startGate.awaitOpen { watchdog.get().checkBeforeConnect() }
            try {
                source.current()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The bridge session values cannot be read.", e)
                throw e
            }
        }
    }

    @Provides
    @Singleton
    fun bridgeConnection(client: BridgeClient): BridgeConnection = client.asBridgeConnection()

    @Provides
    @Singleton
    fun diagProbe(
        commands: BridgeCommands,
        client: BridgeClient,
        @CapabilityWiringScope scope: CoroutineScope,
    ): DiagProbe = CachingDiagProbe(
        source = diagProbeOf(commands),
        health = client.health,
        scope = scope,
    )
}
