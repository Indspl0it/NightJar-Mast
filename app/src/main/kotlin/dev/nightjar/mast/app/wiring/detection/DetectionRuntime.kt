package dev.nightjar.mast.app.wiring.detection

import dev.nightjar.mast.app.wiring.bringup.appStops
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.runtime.checkpoint.AnalyzerCheckpointer
import dev.nightjar.mast.detection.runtime.checkpoint.CheckpointLoop
import dev.nightjar.mast.detection.runtime.checkpoint.CheckpointStore
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryStore
import dev.nightjar.mast.detection.runtime.checkpoint.historyAnalyzersOf
import dev.nightjar.mast.detection.runtime.compile.LoadResult
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import dev.nightjar.mast.detection.runtime.exec.DescriptorFindingLabels
import dev.nightjar.mast.detection.runtime.exec.DetectorScheduler
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.FindingSink
import dev.nightjar.mast.detection.runtime.exec.GateChecker
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.detection.runtime.exec.ThreadCpuClock
import dev.nightjar.mast.detection.runtime.exec.WallClock
import dev.nightjar.mast.replay.pipeline.detection.ActivationInputsAssembler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Writes one line of the detection wiring log. */
fun interface DetectionLog {
    fun log(message: String, error: Throwable?)
}

/** Where the detection runtime is. */
sealed interface DetectionState {
    /** Not started yet. */
    data object NotStarted : DetectionState

    /** Reading and compiling the analyzer descriptors. */
    data object Loading : DetectionState

    /**
     * The scheduler runs.
     *
     * @property loaded the number of analyzers that compiled.
     * @property rejected the descriptor files that were rejected, by file name.
     * @property notBuilt the IDs of the analyzers whose Kotlin code is not in this app yet.
     */
    data class Running(
        val scheduler: DetectorScheduler,
        val loaded: Int,
        val rejected: List<String>,
        val notBuilt: List<String> = emptyList(),
    ) : DetectionState

    /** No analyzer could be loaded, so nothing runs. [reason] is for the log and health screen. */
    data class Failed(val reason: String) : DetectionState
}

/**
 * Builds and runs the detector scheduler.
 *
 * [start] loads the analyzer descriptors on [loadDispatcher], then starts the scheduler on the
 * analyzer view of the event bus, and the checkpoint loop next to it:
 *
 * - Activation is planned again on every change of [capabilities], by [ActivationInputsAssembler].
 * - Each SIM lane imports its saved analyzer states before its first event.
 * - The checkpoint loop saves the lane states at its interval, and once more when the scope stops.
 * - Findings go to [sink].
 *
 * Load errors never stop the app: a descriptor that fails is reported and left out; a load that
 * fails as a whole leaves [state] at [DetectionState.Failed].
 *
 * @param load reads and compiles the descriptors. Called once, on [loadDispatcher].
 * @param checkpointStore the checkpoint store for the IDs of the loaded analyzers.
 * @param historyStore the store of the long-lived analyzer history for the IDs of the loaded
 *   analyzers, or null for no saved history. The history of an analyzer comes back after a restart of
 *   the phone, when its checkpoint is dropped.
 * @param backgrounded one value each time the app goes to the background, which saves the lane states at once.
 */
class DetectionRuntime(
    private val load: () -> LoadResult,
    private val bus: EventBus,
    private val capabilities: Flow<Map<CapabilityId, Availability>>,
    private val contexts: AnalyzerContextSource,
    private val sink: FindingSink,
    private val checkpointStore: (Set<String>) -> CheckpointStore,
    private val simDispatcher: (Int) -> CoroutineDispatcher,
    private val loadDispatcher: CoroutineDispatcher,
    private val clock: MonotonicClock,
    private val wallClock: WallClock,
    private val cpuClock: ThreadCpuClock,
    private val log: DetectionLog,
    private val config: SchedulerConfig = SchedulerConfig(),
    private val gateChecker: GateChecker = GateChecker.NONE,
    private val health: HealthRegistry? = null,
    private val backgrounded: () -> Flow<Unit> = ::appStops,
    private val callContext: CallContext = CallContext.NONE,
    private val historyStore: ((Set<String>) -> HistoryStore)? = null,
) {
    private val started = AtomicBoolean(false)
    private val mutableState = MutableStateFlow<DetectionState>(DetectionState.NotStarted)

    /** The runtime state. */
    val state: StateFlow<DetectionState> = mutableState.asStateFlow()

    /**
     * Starts the runtime in [scope]. A second call does nothing and returns null. Cancelling the
     * returned job, or [scope], stops the scheduler and the checkpoint loop.
     */
    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            mutableState.value = DetectionState.Loading
            val result = try {
                withContext(loadDispatcher) { load() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.log("The analyzer descriptors could not be loaded.", e)
                mutableState.value = DetectionState.Failed(e.message ?: e.javaClass.simpleName)
                reportHealth(SourceState.OFF, REASON_LOAD_FAILED)
                return@launch
            }
            report(result)
            if (result.analyzers.isEmpty()) {
                mutableState.value = DetectionState.Failed(result.listingError ?: "No analyzer descriptor compiled.")
                reportHealth(SourceState.OFF, if (result.listingError != null) REASON_LOAD_FAILED else REASON_NO_ANALYZERS)
                return@launch
            }
            val analyzers = result.analyzers
            val versions = analyzers.associate { it.id to it.descriptor.version }
            val checkpointer = AnalyzerCheckpointer(
                store = checkpointStore(versions.keys),
                versions = versions,
                clock = clock,
                wallClock = wallClock,
                history = historyStore?.invoke(versions.keys),
                historyAnalyzers = historyAnalyzersOf(analyzers),
                onHistoryDrop = { drop ->
                    log.log(
                        "Analyzer history was not used: analyzer=${drop.analyzerId ?: "all"} sim=${drop.simIndex} " +
                            "reason=${drop.reason} bytes=${drop.bytes}.",
                        null,
                    )
                },
            )
            val assembler = ActivationInputsAssembler(analyzers.map { it.descriptor })
            val scheduler = DetectorScheduler(
                bus = bus,
                analyzers = analyzers,
                activationInputs = capabilities.distinctUntilChanged().map { assembler.inputs(it) },
                contexts = contexts,
                sink = sink,
                simDispatcher = simDispatcher,
                clock = clock,
                wallClock = wallClock,
                cpuClock = cpuClock,
                config = config,
                factory = findingFactory(analyzers.map { it.descriptor }),
                restore = { simIndex -> checkpointer.restore(simIndex).states },
                callContext = callContext,
            )
            // Both are children of this job, so cancelling it stops both.
            scheduler.start(this)
            val checkpoints = CheckpointLoop(checkpointer, scheduler)
            launch { checkpoints.run() }
            // The app goes to the background: save the analyzer state now, it may be killed there.
            launch { backgrounded().collect { checkpoints.saveOnce() } }
            mutableState.value = DetectionState.Running(
                scheduler = scheduler,
                loaded = analyzers.size,
                rejected = result.rejected.map { it.source },
                notBuilt = result.notBuilt,
            )
            // Running. Rejected or not built analyzers are named in the reason; the others run.
            // A rejected descriptor is a bundled check that should run and does not: proof of a
            // fault, so the checks read degraded. An analyzer that is not built yet is a known
            // limit of this app, not a fault.
            when {
                result.rejected.isNotEmpty() -> reportHealth(SourceState.DEGRADED, REASON_SOME_REJECTED)
                result.notBuilt.isNotEmpty() -> reportHealth(SourceState.LIVE, REASON_NOT_BUILT)
                else -> reportHealth(SourceState.LIVE, null)
            }
        }
    }

    private fun reportHealth(state: SourceState, reason: String?) {
        val registry = health ?: return
        try {
            registry.report(HEALTH_COMPONENT, PipelineHealth(state, reason, lastDataMs = wallClock.nowMillis().takeIf { it >= 0 }))
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            log.log("The detection health could not be reported.", e)
        }
    }

    /**
     * The finding factory of the loaded analyzers: the names of the declarative findings come from
     * their descriptors, and every finding gets its gate results from [gateChecker].
     */
    internal fun findingFactory(descriptors: List<AnalyzerDescriptor>): FindingFactory =
        FindingFactory(labels = DescriptorFindingLabels(descriptors), gates = gateChecker)

    private fun report(result: LoadResult) {
        result.listingError?.let { log.log(it, null) }
        for (rejected in result.rejected.take(MAX_LOGGED_REJECTIONS)) {
            log.log("Analyzer descriptor ${rejected.source} rejected: ${rejected.messages.take(3).joinToString("; ")}", null)
        }
        if (result.rejected.size > MAX_LOGGED_REJECTIONS) {
            log.log("${result.rejected.size - MAX_LOGGED_REJECTIONS} more analyzer descriptors rejected.", null)
        }
        if (result.unboundKotlin.isNotEmpty()) {
            log.log("Kotlin analyzers that no descriptor names, not run: ${result.unboundKotlin.joinToString()}", null)
        }
        if (result.notBuilt.isNotEmpty()) {
            log.log("Analyzers not built into this app yet, not run: ${result.notBuilt.take(MAX_LOGGED_REJECTIONS).joinToString()}", null)
        }
        log.log("${result.analyzers.size} analyzers loaded, ${result.rejected.size} rejected, ${result.notBuilt.size} not built.", null)
    }

    companion object {
        private const val MAX_LOGGED_REJECTIONS = 64

        /** The Health component ID of the detector scheduler. */
        const val HEALTH_COMPONENT: String = "detector_scheduler"

        /** The descriptors could not be read. No analyzer runs. */
        const val REASON_LOAD_FAILED: String = "detection_load_failed"

        /** No descriptor compiled. No analyzer runs. */
        const val REASON_NO_ANALYZERS: String = "detection_no_analyzers"

        /** The scheduler runs, but some descriptors were rejected. */
        const val REASON_SOME_REJECTED: String = "detection_descriptors_rejected"

        /** The scheduler runs, but some analyzers are not built into this app yet. */
        const val REASON_NOT_BUILT: String = "detection_analyzers_not_built"
    }
}
