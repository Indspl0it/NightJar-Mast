package dev.nightjar.mast.app.wiring.research

import android.content.Context
import android.os.SystemClock
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.contextbus.AnalyzerEventBus
import dev.nightjar.mast.app.wiring.contextbus.LaneDispatchers
import dev.nightjar.mast.app.wiring.detection.DetectionFindingSink
import dev.nightjar.mast.app.wiring.detection.DetectionWiringModule
import dev.nightjar.mast.app.wiring.detection.HistoryFeedingBus
import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.context.gates.ContextAnalyzerSource
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.EventHistories
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.CompileResult
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import dev.nightjar.mast.detection.runtime.exec.DescriptorFindingLabels
import dev.nightjar.mast.detection.runtime.exec.DetectorScheduler
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.detection.runtime.exec.ThreadCpuClock
import dev.nightjar.mast.detection.runtime.exec.WallClock
import dev.nightjar.mast.replay.pipeline.detection.ActivationInputsAssembler
import dev.nightjar.mast.replay.pipeline.detection.BaselineMetricNames
import dev.nightjar.mast.replay.pipeline.detection.ContextFieldTable
import dev.nightjar.mast.replay.pipeline.detection.ContextGateChecker
import dev.nightjar.mast.replay.pipeline.detection.ContractEventFields
import dev.nightjar.mast.replay.pipeline.detection.GatesContextSource
import dev.nightjar.mast.research.plugins.LocalAnalyzerRegistry
import dev.nightjar.mast.research.plugins.PluginStore
import dev.nightjar.mast.store.api.FindingDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Singleton
import dev.nightjar.mast.core.api.service.detection.FindingSink as CorrelatorSink

/**
 * Binds the runtime registry of local plug-in analyzers ([LocalPluginRuntime]).
 *
 * - The plug-ins compile with the same guard schema as the bundled analyzers. Only declarative
 *   plug-ins compile: a plug-in can never bind Kotlin code.
 * - Their scheduler reads the same analyzer view of the event bus and the same capabilities, with
 *   its own gate history. Findings go the same way as the bundled findings.
 * - The stored plug-ins that are on start after the detector scheduler.
 */
@Module
@InstallIn(SingletonComponent::class)
object LocalPluginWiringModule {

    /** The app-start position: just after the detector scheduler. */
    const val LOCAL_PLUGINS_ORDER: Int = DetectionWiringModule.DETECTOR_SCHEDULER_ORDER + 10

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun localPluginRuntime(
        @ApplicationContext context: Context,
        @AnalyzerEventBus bus: EventBus,
        @AppStartScope scope: CoroutineScope,
        registry: CapabilityRegistry,
        correlator: Optional<CorrelatorSink>,
        contextSource: Optional<AnalyzerContextSource>,
        records: ContextRecords,
        callContext: CallContext,
        clock: Clock,
        findingDao: FindingDao,
        simIds: SimIdLookup,
        gateProvider: ContextGateProvider,
    ): LocalPluginRuntime<CompiledAnalyzer> {
        val fields = ContractEventFields()
        val table = ContextFieldTable(fields)
        val compiler by lazy {
            val metrics = BaselineMetricNames.read { context.assets.open(BaselineMetricNames.ASSET_PATH) }
            AnalyzerCompiler(fields.schema(metrics, table.types))
        }
        // A bound context source keeps its own history; else the gates learn from this scheduler's view.
        val gates by lazy {
            ContextAnalyzerSource(records, EventHistories(records.slots), clock).also { it.markHistoryLost() }
        }
        val contexts by lazy { contextSource.orElse(null) ?: GatesContextSource(gates, fields, table) }
        val schedulerBus by lazy { if (contextSource.isPresent) bus else HistoryFeedingBus(bus, gates::observe) }
        val capabilities = registry.availability.map { merged -> merged.mapValues { it.value.availability } }
        val sink = DetectionFindingSink(correlator.orElse(null), findingDao, simIds)
        val config = SchedulerConfig()
        val lanes = LaneDispatchers(Dispatchers.Default, config.maxSimLanes + 1)
        return LocalPluginRuntime<CompiledAnalyzer>(
            compile = { descriptor, _ ->
                (compiler.compile(descriptor, PLUGIN_SOURCE, emptyMap()) as? CompileResult.Ok)?.analyzer
            },
            launch = { analyzers ->
                val descriptors = analyzers.map { it.descriptor }
                val assembler = ActivationInputsAssembler(descriptors)
                DetectorScheduler(
                    bus = schedulerBus,
                    analyzers = analyzers,
                    activationInputs = capabilities.distinctUntilChanged().map { assembler.inputs(it) },
                    contexts = contexts,
                    sink = sink,
                    simDispatcher = lanes,
                    clock = MonotonicClock { SystemClock.elapsedRealtimeNanos() },
                    wallClock = WallClock { System.currentTimeMillis() },
                    cpuClock = ThreadCpuClock.ANDROID,
                    config = config,
                    factory = FindingFactory(DescriptorFindingLabels(descriptors), ContextGateChecker(gateProvider)),
                    callContext = callContext,
                ).start(scope)
            },
            io = Dispatchers.IO,
        )
    }

    @Provides
    fun localAnalyzerRegistry(runtime: LocalPluginRuntime<CompiledAnalyzer>): LocalAnalyzerRegistry = runtime

    @Provides
    @IntoSet
    fun localPluginsTask(
        runtime: Lazy<LocalPluginRuntime<CompiledAnalyzer>>,
        store: Lazy<PluginStore>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "local_plugins"
        override val order: Int = LOCAL_PLUGINS_ORDER

        override fun start() {
            scope.launch {
                val enabled = store.get().plugins().first().filter { !it.disabled }
                runtime.get().loadStored(enabled.map { it.id to it.yaml })
            }
        }
    }

    /** The source name of a plug-in in compile problems. */
    private const val PLUGIN_SOURCE: String = "plugin"
}
