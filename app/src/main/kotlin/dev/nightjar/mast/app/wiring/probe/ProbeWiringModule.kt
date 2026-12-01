package dev.nightjar.mast.app.wiring.probe

import android.content.Context
import android.os.Build
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bridge.runningDevice
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.provider.ModemInfoProvider
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.probe.checks.CapabilityProbe
import dev.nightjar.mast.dal.registry.probe.tier.ProbeCoordinator
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.ProfileMatcher
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import dev.nightjar.mast.dal.registry.qdb.F3MapIndex
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Singleton

/**
 * Builds the capability probe and its coordinator, and runs the probe once the bridge is up.
 *
 * The coordinator probes only when a trigger applies (first run, a new build fingerprint, a new
 * modem build or a new app API level); otherwise it publishes the stored record, so the registry
 * has the last probe results after each app start. The record is in the no-backup app storage.
 * After the probe it checks the over-the-air log mode again while that mode is not known.
 */
@Module
@InstallIn(SingletonComponent::class)
object ProbeWiringModule {
    private const val TAG: String = "NjProbe"
    private const val RECORD_FILE: String = "capability_probe.json"

    @Provides
    @Singleton
    fun commandChannel(
        commands: BridgeCommands,
        client: BridgeClient,
        @AppStartScope scope: CoroutineScope,
    ): BridgeModemCommandChannel = BridgeModemCommandChannel(commands, client.health, scope)

    @Provides
    @Singleton
    fun modemInfo(
        @ApplicationContext context: Context,
        commands: BridgeCommands,
        client: BridgeClient,
        @AppStartScope scope: CoroutineScope,
    ): ModemInfoProvider {
        // The F3 maps of the bundled profiles, read once on first use.
        val maps = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val loader = DeviceProfileLoader.withBundledKey(AndroidAssetProfileSource(context.assets), ProfileLinter())
            F3MapIndex.from(loader.load())
        }
        return BridgeModemInfo(
            commands = commands,
            health = client.health,
            scope = scope,
            f3Maps = { maps.await() },
        )
    }

    @Provides
    @Singleton
    fun capabilityProbe(
        channel: BridgeModemCommandChannel,
        modemInfo: ModemInfoProvider,
        nvStore: NvStore,
        sims: SimProvider,
        monitor: BridgeHealthMonitor,
        chipsets: ChipsetCatalog,
    ): CapabilityProbe = CapabilityProbe(
        sources = AppProbeSources(monitor.availability),
        channel = channel,
        modemInfo = modemInfo,
        nvStore = nvStore,
        simProvider = sims,
        chipsets = chipsets,
    )

    @Provides
    @Singleton
    fun probeCoordinator(
        @ApplicationContext context: Context,
        probe: CapabilityProbe,
        registry: CapabilityRegistry,
        modemInfo: ModemInfoProvider,
    ): ProbeCoordinator = ProbeCoordinator(
        probe = probe,
        registry = registry,
        store = FileProbeRecordStore(File(context.noBackupFilesDir, RECORD_FILE)),
        modemInfo = modemInfo,
        appApiLevel = CORE_API_LEVEL,
    )

    @Provides
    @IntoSet
    fun probeStart(
        @ApplicationContext context: Context,
        coordinator: dagger.Lazy<ProbeCoordinator>,
        monitor: BridgeHealthMonitor,
        bus: Provider<EventBus>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "capability_probe"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            scope.launch {
                try {
                    monitor.availability.first {
                        it.state == BridgeAvailabilityState.UP || it.state == BridgeAvailabilityState.NO_DIAG
                    }
                    val selection = selection(context)
                    val result = coordinator.get().probeIfNeeded(Build.FINGERPRINT, selection)
                    NjLog.i(TAG, "Capability probe: ${result::class.simpleName}.")
                    // Events that bring modem log traffic: a cell is seen, or the app resumes. No timer.
                    val triggers = merge(
                        bus.get().events(EventFilter(types = setOf(EventType.CELL_OBSERVED))).map { },
                        resume.generation.drop(1).map { },
                    )
                    coordinator.get().recheckOtaLogModeIfUnknown(selection, triggers)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    NjLog.w(TAG, "The capability probe failed.", e)
                }
            }
        }
    }

    /** The bundled profile that matches this phone, or no match. */
    private fun selection(context: Context): ProfileSelection {
        val loader = DeviceProfileLoader.withBundledKey(AndroidAssetProfileSource(context.assets), ProfileLinter())
        val match = ProfileMatcher.match(runningDevice(), loader.load().accepted)
        return ProfileSelection(
            profile = match,
            origin = if (match != null) ProfileSelection.Origin.MATCHED else ProfileSelection.Origin.NO_MATCH,
            overrideSaved = false,
            problems = emptyList(),
        )
    }
}
