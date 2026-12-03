package dev.nightjar.mast.app.wiring.health

import android.content.Context
import android.content.pm.PackageManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bringup.InstallFacts
import dev.nightjar.mast.app.wiring.bringup.InstallFactsSource
import dev.nightjar.mast.app.wiring.bringup.SharedInstallFacts
import dev.nightjar.mast.app.wiring.detection.DetectionRuntime
import dev.nightjar.mast.bridge.module.ModuleFiles
import dev.nightjar.mast.hook.host.HookHost
import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergedAvailability
import dev.nightjar.mast.detection.health.registry.PipelineHealthRegistry
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationPipeline
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.ui.health.vm.BatteryUseSource
import dev.nightjar.mast.ui.health.vm.FakeBaseStationSource
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.app.wiring.research.BundledDescriptors
import dev.nightjar.mast.ui.health.vm.StorageUseSource
import dev.nightjar.mast.app.wiring.settingsdata.DatabaseHistoryStorageSize
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.app.wiring.recorder3.EncryptedSliceFiles
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nightjar.contract.v1.NormalizedEvent

/**
 * Binds the one [HealthRegistry] of the app.
 *
 * The registry has no inputs when it is built, so every component that injects it (the
 * reconciler, the place trigger, the restore) can report at once. Until the start task
 * runs, the capabilities read "not known", which is a blind spot but not a fault. The start task
 * then feeds the capability states and the pipeline-health events of the event bus (the analyzer
 * health events among them) into the registry; a failed capability feed is collected again at the
 * next resume event. It also reports the root bridge and the modem data from the bridge
 * monitor, and starts the coverage record of the health feed. It runs right after the capability
 * wiring, before the analyzers start.
 *
 * The [HealthFeed] of the health screen reads the same registry ([RegistryHealthFeed]).
 */
@Module
@InstallIn(SingletonComponent::class)
object HealthWiringModule {

    @Provides
    @Singleton
    fun pipelineHealthRegistry(): PipelineHealthRegistry =
        PipelineHealthRegistry(System::currentTimeMillis).also(::expectCoreComponents)

    /**
     * The components that must report: the detector scheduler and the correlator. Until one of them
     * reports, Health shows it as a blind spot, so a detection that never started or failed never
     * reads as "all clear".
     */
    fun expectCoreComponents(registry: PipelineHealthRegistry) {
        CORE_COMPONENTS.forEach { registry.expect(it) }
    }

    /** The component IDs of [expectCoreComponents]. */
    val CORE_COMPONENTS: List<String> = listOf(DetectionRuntime.HEALTH_COMPONENT, CorrelationPipeline.COMPONENT)

    @Provides
    fun healthRegistry(registry: PipelineHealthRegistry): HealthRegistry = registry

    @Provides
    @Singleton
    fun forwardingFold(): ForwardingFold = ForwardingFold()

    @Provides
    @Singleton
    fun simServicesSource(
        fold: ForwardingFold,
        radio: Provider<LiveRadioState>,
        incidents: Provider<IncidentStore>,
        @ApplicationContext context: Context,
    ): SimServicesSource {
        val voicemail = AndroidVoicemailWatch(
            context,
            VoicemailWatch(PreferencesKeyValueStore(context, VOICEMAIL_PREFS)),
        )
        return SimServicesSource(
            slots = { radio.get().read { it.slots } },
            forwarding = fold::forwarding,
            simCommands = { fromMs, toMs ->
                // The type filter runs in the store before the limit, so an old SIM command is found
                // among many incidents of other types, and no finding is read.
                incidents.get().listSummariesOfType(IncidentType.SIM_COMMAND, fromMs, toMs, SIM_COMMAND_LIMIT)
                    .map { it.sims }
            },
            voicemail = { slot, nowMs -> voicemail.changed(slot, nowMs) },
        )
    }

    /** The preferences file of the voicemail number watch. */
    const val VOICEMAIL_PREFS: String = "voicemail_watch"

    /** The most SIM command incidents read for the SIM apps row. */
    const val SIM_COMMAND_LIMIT: Int = 500

    /**
     * The one install facts source of the process: boot module and LSPosed hook. The module folders
     * are read once at the first collection and once at each resume event (never on a timer), for the
     * bridge keeper, the provider runner and the health sources together.
     */
    @Provides
    @Singleton
    fun sharedInstallFacts(
        moduleFiles: ModuleFiles,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): SharedInstallFacts = InstallFactsSource.shared(
        moduleActive = { InstallFactsSource.moduleActive(moduleFiles.readFolders()) },
        hookProcesses = HookHost.hub.processes,
        resume = resume,
        scope = scope,
    )

    @Provides
    @Singleton
    fun accessFacts(shared: SharedInstallFacts): AccessFacts =
        AccessFacts(shared.facts.map<InstallFacts, InstallFacts?> { it })

    @Provides
    @Singleton
    fun registryHealthFeed(
        registry: HealthRegistry,
        modemHealth: Provider<ModemHealthDao>,
        samples: Provider<SampleStore>,
        services: SimServicesSource,
        access: AccessFacts,
        @ApplicationContext context: Context,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): RegistryHealthFeed {
        val seen = StoredSeen(
            samples = { samples.get() },
            gaps = { fromMs, toMs ->
                modemHealth.get().gaps(fromMs, toMs).mapNotNull { gap ->
                    val end = gap.endMs ?: toMs
                    if (end > gap.startMs) TimeSpan(gap.startMs, end) else null
                }
            },
        )
        return RegistryHealthFeed(
            registry = registry,
            wallMs = System::currentTimeMillis,
            restarts = { fromMs, toMs -> restartsOf(modemHealth.get().restarts(fromMs, toMs)) },
            seenHistory = seen::spans,
            simServices = services::read,
            monitoringSinceMs = { installTimeMs(context) },
            refreshOn = resume.generation.drop(1).map { },
            shareScope = scope,
            access = access.facts,
        )
    }

    /**
     * The battery use of the Health screen. Only the Health screen reads it, once per opening: the
     * read is a root dump, so it never runs for Status, Settings, the tile or the widget.
     */
    @Provides
    fun batteryUseSource(@IoDispatcher io: CoroutineDispatcher): BatteryUseSource = RootBatteryUseSource(io)

    /**
     * The disk space of the cost rows of the Monitoring screen: the store database and the recorder
     * slices. It reads file sizes only, once per opening of the screen.
     */
    @Provides
    fun storageUseSource(
        @ApplicationContext context: Context,
        @IoDispatcher io: CoroutineDispatcher,
    ): StorageUseSource = StoreStorageUseSource(
        database = DatabaseHistoryStorageSize({ context.getDatabasePath(StoreKeys.DATABASE_NAME) }, io)::bytes,
        slicesFolder = { File(context.filesDir, EncryptedSliceFiles.FOLDER) },
        io = io,
    )

    /** The fake base station reports of the Monitoring screen, from the stored findings. */
    @Provides
    fun fakeBaseStationSource(
        findings: FindingDao,
        descriptors: BundledDescriptors,
        @IoDispatcher io: CoroutineDispatcher,
    ): FakeBaseStationSource = StoredFakeBaseStationSource(
        findings = findings,
        signals = { StoredFakeBaseStationSource.signalsOf(descriptors.all()) },
        io = io,
    )

    /** When this app was first installed, or 0 when the system cannot say. */
    internal fun installTimeMs(context: Context): Long = try {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0)).firstInstallTime
    } catch (_: PackageManager.NameNotFoundException) {
        0L
    }

    /**
     * The seen time from `fromMs` to `toMs`: all the time since the first stored serving cell sample
     * or minute rollup, except the stored monitoring gaps. A sample is a step that holds until the
     * next one, so a quiet radio is seen time; only a recorded gap is blind.
     */
    class StoredSeen(
        private val samples: () -> SampleStore,
        private val gaps: suspend (fromMs: Long, toMs: Long) -> List<TimeSpan>,
    ) {
        @Volatile
        private var firstSeenMs: Long? = null

        suspend fun spans(fromMs: Long, toMs: Long): List<TimeSpan> {
            val first = firstSeen(toMs) ?: return emptyList()
            val start = maxOf(fromMs, first)
            if (start >= toMs) return emptyList()
            return seenSpansOf(start, toMs, gaps(start, toMs))
        }

        /** The start of the first minute with data. It never moves later, so it is read once. */
        private suspend fun firstSeen(toMs: Long): Long? {
            firstSeenMs?.let { return it }
            val store = samples()
            val day = SEEN_SLOTS.flatMap { store.activeBuckets(it, 0L, toMs, DAY_MS) }.minOrNull() ?: return null
            val minute = SEEN_SLOTS.flatMap { store.activeBuckets(it, day, minOf(day + DAY_MS, toMs), SEEN_BUCKET_MS) }
                .minOrNull() ?: return null
            firstSeenMs = minute
            return minute
        }
    }

    /** The SIM slots whose samples count as seen time: the first two. */
    private val SEEN_SLOTS: List<SimSlot> = listOf(SimSlot(0), SimSlot(1))

    /** The precision of the first seen time: one minute. */
    const val SEEN_BUCKET_MS: Long = 60_000L

    private const val DAY_MS: Long = 24L * 60L * 60L * 1000L

    /** The part of `[startMs, endMs)` that no span of [gaps] covers, in time order. */
    fun seenSpansOf(startMs: Long, endMs: Long, gaps: List<TimeSpan>): List<TimeSpan> {
        val out = ArrayList<TimeSpan>()
        var cursor = startMs
        for (gap in gaps.sortedBy { it.startMs }) {
            if (gap.startMs > cursor) out += TimeSpan(cursor, minOf(gap.startMs, endMs))
            cursor = maxOf(cursor, gap.endMs)
            if (cursor >= endMs) break
        }
        if (cursor < endMs) out += TimeSpan(cursor, endMs)
        return out.filter { it.endMs > it.startMs }
    }

    /**
     * The modem restarts of the stored [rows], in time order. The store has no outage length, so
     * the duration is 0 (the restart is a point in time). The cause is the reason of the row, when it has one.
     */
    fun restartsOf(rows: List<ModemRestartRow>): List<ModemRestart> =
        rows.filter { it.tsMs >= 0 }.sortedBy { it.tsMs }.map {
            ModemRestart(atMs = it.tsMs, durationMs = 0L, cause = it.reason?.trim()?.takeIf(String::isNotEmpty))
        }

    @Provides
    fun healthFeed(feed: RegistryHealthFeed): HealthFeed = feed

    @Provides
    @IntoSet
    @Suppress("LongParameterList")
    fun healthFeedTask(
        registry: Provider<PipelineHealthRegistry>,
        capabilities: Provider<CapabilityRegistry>,
        bus: Provider<EventBus>,
        bridge: Provider<BridgeHealthMonitor>,
        feed: Provider<RegistryHealthFeed>,
        fold: ForwardingFold,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = HealthFeedTask {
        val target = registry.get()
        scope.launch {
            bus.get().events(EventFilter(types = setOf(EventType.FORWARDING_STATE))).collect { fold.apply(it) }
        }
        target.start(
            capabilities = capabilityStates(capabilities.get()),
            events = healthEvents(bus.get()),
            scope = scope,
            restartOn = resumeEvents(resume),
        )
        val availability = bridge.get().availability
        scope.launch { availability.collect { BridgeHealthSources.report(target, it) } }
        feed.get().start(scope)
    }

    /** The order of the feed task: after the capability wiring, before the analyzers. */
    const val HEALTH_FEED_ORDER: Int = AppStartOrder.CAPABILITY_WIRING + 10

    /** The capability states of [registry], without the merge details. */
    fun capabilityStates(registry: CapabilityRegistry): Flow<Map<CapabilityId, Availability>> =
        registry.availability.map(::plainAvailability)

    /**
     * The resume events of [resume] that come after the collection starts. The current generation
     * is dropped, so a new collector waits for the next real event and never gets an old one.
     */
    fun resumeEvents(resume: ResumeSignal): Flow<Unit> = resume.generation.drop(1).map { }

    /** The pipeline-health events of [bus]. */
    fun healthEvents(bus: EventBus): Flow<NormalizedEvent> =
        bus.events(EventFilter(types = setOf(EventType.PIPELINE_HEALTH)))

    /** [merged] without the merge details. */
    fun plainAvailability(merged: Map<CapabilityId, MergedAvailability>): Map<CapabilityId, Availability> =
        merged.mapValues { (_, value) -> value.availability }
}

/** Starts the health feeds once. A second [start] does nothing. */
internal class HealthFeedTask(private val begin: () -> Unit) : AppStartTask {
    private val started = AtomicBoolean(false)

    override val name: String = "health_registry_feed"
    override val order: Int = HealthWiringModule.HEALTH_FEED_ORDER

    override fun start() {
        if (started.compareAndSet(false, true)) begin()
    }
}
