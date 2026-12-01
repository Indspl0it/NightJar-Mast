package dev.nightjar.mast.app.wiring.detection

import android.content.Context
import android.os.SystemClock
import dagger.BindsOptionalOf
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dev.nightjar.mast.app.wiring.contextbus.AnalyzerEventBus
import dev.nightjar.mast.app.wiring.contextbus.LaneDispatchers
import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.context.gates.ContextAnalyzerSource
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.EventHistories
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.freshOrNull
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.detection.analyzers.second_sim_witness.SecondSimWitness
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAssetSource
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.AssetManagerAnalyzerSource
import dev.nightjar.mast.detection.runtime.compile.DescriptorLoader
import dev.nightjar.mast.detection.runtime.compile.LoadResult
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import dev.nightjar.mast.detection.runtime.exec.GateChecker
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.detection.runtime.exec.ThreadCpuClock
import dev.nightjar.mast.detection.runtime.exec.WallClock
import dev.nightjar.mast.replay.pipeline.detection.BaselineMetricNames
import dev.nightjar.mast.replay.pipeline.detection.ContextFieldTable
import dev.nightjar.mast.replay.pipeline.detection.ContextGateChecker
import dev.nightjar.mast.replay.pipeline.detection.ContractEventFields
import dev.nightjar.mast.replay.pipeline.detection.GatesContextSource
import dev.nightjar.mast.store.api.AnalyzerHistoryDao
import dev.nightjar.mast.store.api.AnalyzerStateDao
import dev.nightjar.mast.store.api.FindingDao
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import dev.nightjar.mast.app.wiring.bringup.appStops
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.InputStream
import java.util.Optional
import javax.inject.Singleton
import dev.nightjar.mast.core.api.service.detection.FindingSink as CorrelatorSink

/**
 * Wires the detector scheduler into the app, so the bundled analyzers run.
 *
 * - The descriptors come from the merged `assets/analyzers/` folder of the app; Kotlin analyzers
 *   join through the Hilt map below (`@IntoMap @StringKey("<descriptor id>")`).
 * - The guard compiler checks each guard against the contract event fields and the baseline
 *   metrics.
 * - The scheduler reads the analyzer view of the event bus (every event went through the context
 *   stage), and plans activation again on every change of the capability registry.
 * - Findings go to the correlator when it is bound, else to the store's finding table.
 * - Checkpoints live in the store's analyzer state table and come back when a lane opens.
 * - Guards read the gate functions of the context module ([GatesContextSource]): SIM context,
 *   call state and per-SIM event history. A bound context source replaces it.
 * - It starts as an app-start task after the recorder.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class DetectionWiringModule {

    /** The Kotlin analyzers, by descriptor ID. Empty until an analyzer module contributes. */
    @Multibinds
    abstract fun kotlinAnalyzers(): Map<String, Analyzer>

    /** The correlator's finding intake, once it is wired. */
    @BindsOptionalOf
    abstract fun optionalCorrelatorSink(): CorrelatorSink

    /** The production context source with the gate functions, once it is wired. */
    @BindsOptionalOf
    abstract fun optionalAnalyzerContextSource(): AnalyzerContextSource

    companion object {
        private const val TAG = "NightJarDetection"

        /** The app-start position: after the recorder, so recorded events and analysis line up. */
        const val DETECTOR_SCHEDULER_ORDER: Int = 250

        @Provides
        @Singleton
        fun detectionRuntime(
            @ApplicationContext context: Context,
            @AnalyzerEventBus bus: EventBus,
            registry: CapabilityRegistry,
            kotlinAnalyzers: Map<String, @JvmSuppressWildcards Analyzer>,
            correlator: Optional<CorrelatorSink>,
            contextSource: Optional<AnalyzerContextSource>,
            records: ContextRecords,
            callContext: CallContext,
            clock: Clock,
            findingDao: FindingDao,
            simIds: SimIdLookup,
            analyzerStateDao: AnalyzerStateDao,
            analyzerHistoryDao: AnalyzerHistoryDao,
            gateProvider: ContextGateProvider,
            witnesses: WitnessLog,
            ruleWitness: SecondSimWitness,
            health: HealthRegistry,
        ): DetectionRuntime {
            val assets = context.assets
            val witness = DetectionWiring.witnessObserver(witnesses, records, ruleWitness)
            val config = SchedulerConfig()
            return DetectionWiring.runtime(
                health = health,
                gateChecker = ContextGateChecker(gateProvider),
                observeFinding = { finding -> witness(finding) },
                source = AssetManagerAnalyzerSource(assets),
                metricsConfig = { assets.open(BaselineMetricNames.ASSET_PATH) },
                kotlinAnalyzers = kotlinAnalyzers,
                bus = bus,
                capabilities = registry.availability.map { merged -> merged.mapValues { it.value.availability } },
                contextSource = contextSource.orElse(null),
                gates = gatesSource(records, clock),
                callContext = callContext,
                correlator = correlator.orElse(null),
                findingDao = findingDao,
                simIds = simIds,
                analyzerStateDao = analyzerStateDao,
                analyzerHistoryDao = analyzerHistoryDao,
                // One serial dispatcher per SIM lane, plus the device lane.
                simDispatcher = LaneDispatchers(Dispatchers.Default, config.maxSimLanes + 1),
                loadDispatcher = Dispatchers.IO,
                clock = MonotonicClock { SystemClock.elapsedRealtimeNanos() },
                wallClock = WallClock { System.currentTimeMillis() },
                cpuClock = ThreadCpuClock.ANDROID,
                log = DetectionLog { message, error ->
                    if (error == null) NjLog.i(TAG, message) else NjLog.w(TAG, message, error)
                },
                config = config,
            )
        }

        @Provides
        @IntoSet
        fun detectorSchedulerTask(runtime: Lazy<DetectionRuntime>): AppStartTask = object : AppStartTask {
            override val name: String = "detector_scheduler"
            override val order: Int = DETECTOR_SCHEDULER_ORDER

            // The runtime is built here, not when the task set is built; loading runs off the
            // main thread inside the runtime.
            override fun start() {
                runtime.get().start(detectionScope())
            }
        }

        /**
         * The gate source over the context records and one event history per SIM slot. The process
         * did not see the events before it started, so that time is marked lost: `count` over it
         * is unknown, and `seen` is unknown unless an event was seen since.
         */
        private fun gatesSource(records: ContextRecords, clock: Clock): ContextAnalyzerSource =
            ContextAnalyzerSource(records, EventHistories(records.slots), clock).also { it.markHistoryLost() }

        private fun detectionScope(): CoroutineScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                NjLog.e(TAG, "A detection job failed.", error)
            },
        )
    }
}

/** Builds the detection runtime from its parts. The Hilt module and the wiring test share it. */
internal object DetectionWiring {

    fun runtime(
        source: AnalyzerAssetSource,
        metricsConfig: () -> InputStream,
        kotlinAnalyzers: Map<String, Analyzer>,
        bus: EventBus,
        capabilities: Flow<Map<CapabilityId, Availability>>,
        contextSource: AnalyzerContextSource?,
        gates: ContextAnalyzerSource,
        correlator: CorrelatorSink?,
        findingDao: FindingDao,
        simIds: SimIdLookup,
        analyzerStateDao: AnalyzerStateDao,
        simDispatcher: (Int) -> CoroutineDispatcher,
        loadDispatcher: CoroutineDispatcher,
        clock: MonotonicClock,
        wallClock: WallClock,
        cpuClock: ThreadCpuClock,
        log: DetectionLog,
        config: SchedulerConfig = SchedulerConfig(),
        gateChecker: GateChecker = GateChecker.NONE,
        observeFinding: (Finding) -> Unit = {},
        health: HealthRegistry? = null,
        backgrounded: () -> Flow<Unit> = ::appStops,
        callContext: CallContext = CallContext.NONE,
        analyzerHistoryDao: AnalyzerHistoryDao? = null,
    ): DetectionRuntime {
        val fields = ContractEventFields()
        val table = ContextFieldTable(fields)
        val load: () -> LoadResult = {
            val schema = fields.schema(BaselineMetricNames.read(metricsConfig), table.types)
            DescriptorLoader(source, AnalyzerCompiler(schema)).load(kotlinAnalyzers)
        }
        // A bound override source keeps its own history; the gate source learns from the
        // scheduler's view of the bus, each event before its analyzer steps.
        val contexts = contextSource ?: GatesContextSource(gates, fields, table)
        val schedulerBus = if (contextSource == null) HistoryFeedingBus(bus, gates::observe) else bus
        return DetectionRuntime(
            load = load,
            bus = schedulerBus,
            capabilities = capabilities,
            contexts = contexts,
            sink = DetectionFindingSink(correlator, findingDao, simIds, observeFinding),
            checkpointStore = { ids -> DaoCheckpointStore(analyzerStateDao, ids) },
            simDispatcher = simDispatcher,
            loadDispatcher = loadDispatcher,
            clock = clock,
            wallClock = wallClock,
            cpuClock = cpuClock,
            log = log,
            config = config,
            gateChecker = gateChecker,
            health = health,
            backgrounded = backgrounded,
            callContext = callContext,
            historyStore = analyzerHistoryDao?.let { dao -> { _: Set<String> -> DaoHistoryStore(dao, log) } },
        )
    }

    /**
     * Records the behaviour tags of each SIM finding in [witnesses], with the network that its SIM
     * used at the finding time (null when not known: such an entry never witnesses). When
     * [ruleWitness] is given, it also gets each SIM finding as a signal for the witness rules.
     */
    fun witnessObserver(
        witnesses: WitnessLog,
        records: ContextRecords,
        ruleWitness: SecondSimWitness? = null,
    ): (Finding) -> Unit = { finding ->
        if (!finding.sim.isDevice) {
            val plmn = records.record(finding.sim)?.value?.servingPlmn.freshOrNull(finding.tsElapsedNs)
            witnesses.recordFinding(finding, plmn)
            ruleWitness?.observeFinding(finding)
        }
    }
}
