package dev.nightjar.mast.app.wiring.readmodels

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.baseline.BaselinesConfigReader
import dev.nightjar.mast.app.wiring.bringup.BringUpWiringModule
import dev.nightjar.mast.app.wiring.health.RegistryHealthFeed
import dev.nightjar.mast.app.wiring.research.BundledDescriptors
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.read.BaselineReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMap
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMapSource
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import dev.nightjar.mast.research.nv.EfsReader
import dev.nightjar.mast.research.qmi.QmiClient
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import javax.inject.Provider
import javax.inject.Singleton
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry as CapabilityView

/**
 * Binds the read models that the screens read, on the live event bus, the store, the capability
 * registry and the bridge:
 *
 * - Status: [VerdictFeed] and [RadioLiveFeed].
 * - Protect and modem rules: [ProtectionStateReader].
 * - NV explorer: [EfsReader] on the read-only EFS commands of the bridge.
 * - QMI console: [QmiClient] on the read-only QMI request command of the bridge.
 *
 * Each screen module declares its port as an optional binding, so binding it here replaces the
 * screen's "not available" state with real data.
 */
@Module
@InstallIn(SingletonComponent::class)
object ReadModelsWiringModule {
    /** Just before the backends start, so the live radio state sees the first event. */
    const val LIVE_RADIO_ORDER: Int = BringUpWiringModule.PROVIDER_RUNNER_ORDER - 1

    private val wallClock: () -> Long = System::currentTimeMillis

    @Provides
    @Singleton
    fun liveRadioState(bus: EventBus, @AppStartScope scope: CoroutineScope): LiveRadioState =
        LiveRadioState(bus = bus, scope = scope, clock = wallClock, log = { NjLog.i("NightJarBringUp", it) })

    @Provides
    @IntoSet
    fun liveRadioTask(state: Provider<LiveRadioState>): AppStartTask = object : AppStartTask {
        override val name: String = "live_radio_state"
        override val order: Int = LIVE_RADIO_ORDER

        override fun start() {
            state.get().start()
        }
    }

    @Provides
    @Singleton
    fun radioLiveFeed(
        state: LiveRadioState,
        samples: SampleStore,
        changes: TableChanges,
        resume: ResumeSignal,
        health: Provider<ModemHealthDao>,
        events: Provider<EventDao>,
    ): RadioLiveFeed = BusRadioLiveFeed(
        state = state,
        samples = samples,
        clock = wallClock,
        changes = changes,
        refreshOn = resume.generation.drop(1).map { },
        gaps = simGapsOf(
            rows = { fromMs, toMs -> health.get().gaps(fromMs, toMs) },
            simIdFor = { sim, atMs -> events.get().simIdForSlot(sim, atMs) },
        ),
    )

    /**
     * The gaps of one SIM from the stored rows: the rows of the SIM and the rows of the whole
     * phone. The SIM row is looked up at both ends of the range, so a SIM swap reads both SIMs of
     * the slot. A gap that is still open ends at the end of the range.
     */
    internal fun simGapsOf(
        rows: suspend (Long, Long) -> List<MonitoringGapRow>,
        simIdFor: suspend (SimSlot, Long) -> Long?,
    ): SimGaps = { sim, fromMs, toMs ->
        val ids = setOfNotNull(simIdFor(sim, fromMs), simIdFor(sim, toMs))
        rows(fromMs, toMs).filter { it.simId == null || it.simId in ids }.mapNotNull { gap ->
            val start = gap.startMs.coerceAtLeast(0L)
            val end = gap.endMs ?: toMs
            if (end > start) TimeSpan(start, end) else null
        }
    }

    @Provides
    @Singleton
    fun verdictFeed(
        incidents: IncidentStore,
        state: LiveRadioState,
        health: RegistryHealthFeed,
        samples: SampleStore,
        capabilities: CapabilityView,
        descriptors: BundledDescriptors,
    ): VerdictFeed =
        // The monitoring word comes from the health feed: one rule for Status, Health, tile and widget.
        // The sample store gives the type before a drop and the last values while the monitoring starts.
        // The capability registry says which check families this phone can see.
        StoreVerdictFeed(
            incidents = incidents,
            radio = state,
            monitoring = health.monitoringView(),
            clock = wallClock,
            samples = samples,
            log = { NjLog.i(STATUS_TAG, it) },
            capable = capableFamilies(capabilities, descriptors),
        )

    /**
     * The check families that this phone can see, again at each capability change. The detector
     * descriptors are read once, off the main thread. With no readable descriptor no family is
     * capable, so every check shows "not seen" (neutral), and that is logged.
     */
    private fun capableFamilies(capabilities: CapabilityView, descriptors: BundledDescriptors): Flow<Set<CheckKind>> =
        flow {
            val needs = withContext(Dispatchers.IO) { StoreVerdictFeed.familyRequirements(descriptors.all()) }
            if (needs.isEmpty()) NjLog.w(STATUS_TAG, "No detector descriptor was read; every check shows not seen.")
            emitAll(capabilities.availability.map { StoreVerdictFeed.capableFamilies(needs, capabilities::resolve) })
        }.distinctUntilChanged()

    @Provides
    @Singleton
    fun baselineReader(
        @ApplicationContext context: Context,
        events: EventStore,
        samples: SampleStore,
        changes: TableChanges,
        resume: ResumeSignal,
        preferences: PreferenceStore,
    ): BaselineReader {
        // The learning days come from the baselines config file, as for the baseline engine.
        // Publication mode: the file read never runs under a lock.
        val learning by lazy(LazyThreadSafetyMode.PUBLICATION) { learningDaysOf(context) }
        val rawDays = preferences.get(KeepHistoryPrefs.RAW_DAYS)
        return StoreBaselineReader(
            events = events,
            samples = samples,
            changes = changes,
            clock = wallClock,
            // A new Keep history choice changes how far back the events reach: read again.
            refreshOn = merge(resume.generation.drop(1).map { }, rawDays.distinctUntilChanged().drop(1).map { }),
            learningDays = { withContext(Dispatchers.IO) { learning } },
            retentionDays = { KeepHistoryPrefs.rawDays(rawDays.first()) },
            log = { NjLog.i(STATUS_TAG, it) },
        )
    }

    /** The learning days of the baselines config file, or the engine default when it cannot be read (logged). */
    private fun learningDaysOf(context: Context): Int {
        val read = try {
            BaselinesConfigReader.parse(
                context.assets.open(BaselinesConfigReader.ASSET).use { it.readBytes().decodeToString() },
            )
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(STATUS_TAG, "The baselines config file could not be read; the default learning days are used.", e)
            BaselinesConfigReader.parse("")
        }
        read.problems.forEach { NjLog.w(STATUS_TAG, it) }
        return read.config.learningDays
    }

    private const val STATUS_TAG = "NightJarStatus"

    /**
     * The shield state. A modem setting feature that the modem setting map of the matched device profile does not
     * name has no file to change on this phone, so its shield is not available there: the screens show "Absent on
     * this phone" and offer no switch for it.
     */
    @Provides
    @Singleton
    fun protectionStateReader(
        descriptors: FeatureDescriptorSource,
        registry: CapabilityRegistry,
        policies: PolicyStateStore,
        nvFeatures: NvFeatureMapSource,
    ): ProtectionStateReader = RegistryProtectionStateReader(
        descriptors = descriptors,
        registry = registry,
        policies = policies,
        clock = wallClock,
        unsupported = { unsupportedNvFeatures(nvFeatures.current()) },
    )

    /** The modem setting features that [map] does not name. With no map, this phone supports none of them. */
    internal fun unsupportedNvFeatures(map: NvFeatureMap?): Set<String> =
        NvHardeningAction.FEATURES.toSet() - map?.featureIds.orEmpty()

    @Provides
    @Singleton
    fun qmiClient(commands: BridgeCommands): QmiClient = BridgeQmiClient { service, messageId, tlvs ->
        commands.qmiRequest(service, messageId, tlvs)
    }

    @Provides
    @Singleton
    fun efsReader(commands: BridgeCommands): EfsReader = BridgeEfsReader(
        list = { path -> commands.efsList(path) },
        read = { path, maxBytes -> commands.efsRead(path, maxBytes) },
    )
}
