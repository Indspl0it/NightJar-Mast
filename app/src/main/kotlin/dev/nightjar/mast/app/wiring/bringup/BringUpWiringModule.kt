package dev.nightjar.mast.app.wiring.bringup

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.BuildConfig
import dev.nightjar.mast.app.wiring.bridge.AppSigningPin
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeConnectTriggers
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.watchdog.BridgeSupervisor
import dev.nightjar.mast.bridge.watchdog.BridgeWatchdog
import dev.nightjar.mast.bridge.watchdog.LauncherActions
import dev.nightjar.mast.bridge.watchdog.RestartOwner
import dev.nightjar.mast.bridge.watchdog.RootCrashReports
import dev.nightjar.mast.bridge.watchdog.WatchdogState
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.profile.Ed25519DataVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import dev.nightjar.mast.hook.host.HookHost
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Brings the monitoring up at app start:
 *
 * - [BridgeKeeper]: when root is granted, the launcher watchdog installs and starts the packaged
 *   root bridge and keeps it running. The bridge client (started by the capability wiring) then
 *   connects to it.
 * - [ProviderRunner]: probes the observation backends into the capability registry, starts them
 *   and publishes their events on the event bus, where the recorder, the detectors and the screens
 *   read them.
 */
@Module
@InstallIn(SingletonComponent::class)
object BringUpWiringModule {
    private const val TAG = "NightJarBringUp"

    /** Just after the capability wiring, which starts the root check and the bridge client. */
    const val BRIDGE_KEEPER_ORDER: Int = AppStartOrder.CAPABILITY_WIRING + 1

    /** After every other task, so each reader of the event bus collects before the first event. */
    const val PROVIDER_RUNNER_ORDER: Int = AppStartOrder.DEFAULT + 100

    private const val SHUTDOWN_TIMEOUT_MS = 3_000L

    @Provides
    @Singleton
    fun bridgeLauncher(
        @ApplicationContext context: Context,
        commands: BridgeCommands,
        client: BridgeClient,
    ): BridgeLauncher {
        val shell = BridgeLauncher.SuShell()
        return BridgeLauncher(
            shell = shell,
            nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            expectedSha256 = BridgeBinarySha.forAbis(Build.SUPPORTED_ABIS.toList(), BridgeBinarySha::buildConfigValue),
            appUid = Process.myUid(),
            // Never a second connection: the client's session is the only one the app opens.
            probe = SessionAwareBridgeProbe(
                sessionUp = { client.health.value.state == BridgeState.UP },
                listening = RootSocketListenCheck(shell),
            ),
            stopper = CommandBridgeStopper { commands.shutdownBridge(SHUTDOWN_TIMEOUT_MS) },
            // Waits for the client health to say UP, never in a loop. The launcher runs on the
            // watchdog thread, never on the main thread.
            awaitAlive = BlockingBridgeWait(
                states = client.health,
                isUp = { it.state == BridgeState.UP },
                failLoudly = BuildConfig.DEBUG,
            )::await,
            // The client connects at once after the start script, not after a retry wait.
            onStarted = client::reconnectNow,
            startShell = shell,
            recorder = { provider, version -> NjLog.i(TAG, "Root provider: $provider $version") },
            certPin = installedCertPin(context),
            dataKey = installedDataKey(context),
        )
    }

    /**
     * The data signing key of the installed app, read from its bundled public key file. Null when
     * it cannot be read; the bridge then keeps its built-in key.
     */
    private fun installedDataKey(context: Context): String? = try {
        context.assets.open(Ed25519DataVerifier.PUBLIC_KEY_ASSET).use { input ->
            AppDataKey.hexOf(String(input.readNBytes(Ed25519DataVerifier.MAX_KEY_FILE_BYTES), Charsets.UTF_8))
        }
    } catch (e: java.io.IOException) {
        NjLog.w(TAG, "The data signing key cannot be read.", e)
        null
    }

    /**
     * The signing certificate digest of the installed app, as the bridge pins it: read from the
     * package manager, never from a build constant, so every signing key gets its own pin. Null
     * when it cannot be read; the bridge then keeps its built-in pin.
     */
    private fun installedCertPin(context: Context): String? = try {
        AppSigningPin.identity(context).certPin?.joinToString("") { "%02x".format(it) }
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The signing certificate cannot be read.", e)
        null
    }

    @Provides
    @Singleton
    fun launcherWatchdog(launcher: BridgeLauncher, client: BridgeClient): BridgeWatchdog {
        val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "nj-bridge-watchdog").apply { isDaemon = true }
        }
        val last = AtomicReference<String?>(null)
        return BridgeWatchdog(
            supervisor = BridgeSupervisor(RestartOwner.APP, SystemClock.elapsedRealtime()),
            actions = LauncherActions(
                launcher = launcher,
                crashReports = RootCrashReports(BridgeLauncher.SuShell()),
                // start() alone does nothing while the client waits between attempts.
                connectNow = {
                    client.start()
                    client.reconnectNow()
                },
            ),
            executor = executor,
            clock = SystemClock::elapsedRealtime,
            listener = { state ->
                val text = describe(state)
                if (last.getAndSet(text) != text) NjLog.i(TAG, "Bridge watchdog: $text")
            },
        )
    }

    @Provides
    @Singleton
    fun bridgeKeeper(
        @ApplicationContext context: Context,
        monitor: BridgeHealthMonitor,
        client: BridgeClient,
        watchdog: BridgeWatchdog,
        installFacts: SharedInstallFacts,
        @AppStartScope scope: CoroutineScope,
    ): BridgeKeeper {
        // The boot module restarts the bridge too: while it is active, only the module starts it, so
        // the module and the app never start the bridge at the same time. The module folders are read
        // once for the process, through the shared install facts.
        scope.launch {
            installFacts.moduleActive
                .collect { active ->
                    watchdog.setRestartOwner(if (active) RestartOwner.MODULE else RestartOwner.APP)
                }
        }
        return keeperOf(context, monitor, client, watchdog, scope)
    }

    private fun keeperOf(
        context: Context,
        monitor: BridgeHealthMonitor,
        client: BridgeClient,
        watchdog: BridgeWatchdog,
        scope: CoroutineScope,
    ): BridgeKeeper = BridgeKeeper(
        availability = monitor.availability,
        health = client.health,
        watchdog = WatchdogPort.of(watchdog),
        scope = scope,
        wakeups = appStarts(),
        reconnectNow = client::reconnectNow,
        // One watchdog start request for each unlock, screen on or power event.
        triggers = BridgeConnectTriggers.of(context),
    )

    @Provides
    @Singleton
    fun providerRunner(
        providers: Set<@JvmSuppressWildcards ObservationProvider>,
        registry: CapabilityRegistry,
        bus: EventBus,
        monitor: BridgeHealthMonitor,
        installFacts: SharedInstallFacts,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): ProviderRunner = ProviderRunner(
        providers = providers.sortedBy { it.meta.id },
        registry = registry,
        bus = bus,
        availability = monitor.availability,
        scope = scope,
        resume = resume,
        install = installFacts.facts,
        // A hook that installs after the first probe supplies its capability only at the next probe.
        probeTriggers = HookHost.hub.processes.map { processes -> processes.map { it.processName to it.hookIds } }.distinctUntilChanged(),
        log = object : ProviderRunner.RunnerLog {
            override fun info(message: String) {
                NjLog.i(TAG, message)
            }

            override fun warn(message: String, error: Throwable?) {
                NjLog.w(TAG, message, error)
            }
        },
    )

    @Provides
    @IntoSet
    fun bridgeKeeperTask(keeper: Provider<BridgeKeeper>): AppStartTask = object : AppStartTask {
        override val name: String = "bridge_keeper"
        override val order: Int = BRIDGE_KEEPER_ORDER

        override fun start() {
            keeper.get().start()
        }
    }

    @Provides
    @IntoSet
    fun providerRunnerTask(runner: Provider<ProviderRunner>): AppStartTask = object : AppStartTask {
        override val name: String = "provider_runner"
        override val order: Int = PROVIDER_RUNNER_ORDER

        override fun start() {
            runner.get().start()
        }
    }

    /** The watchdog state for the log, without the crash report text. */
    internal fun describe(state: WatchdogState): String =
        "running=${state.bridgeRunning} status=${state.status::class.simpleName} owner=${state.owner}"
}
