package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.correlation.rules.CorrelationRuleLoader
import dev.nightjar.mast.correlation.types.IncidentTypeCardLoader
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.CompileResult
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.compile.DescriptorLoader
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationInputs
import dev.nightjar.mast.replay.pipeline.correlation.DescriptorIndex
import dev.nightjar.mast.replay.pipeline.detection.BaselineMetricNames
import dev.nightjar.mast.replay.pipeline.detection.ContextFieldTable
import dev.nightjar.mast.replay.pipeline.detection.ContractEventFields

/**
 * Replays stored or imported events through the full pipeline of the app, on the phone and on a PC:
 * the context stage, the gate functions, the analyzers and the correlator. It is the same code
 * that the app runs; only the clock, the stores and the outputs are the replay's own.
 *
 * - Clock: event time only ([VirtualClock]). The `after:` timers, the windows, the gate timers and
 *   the correlator times run on the time of the recording, as fast as the events can be read.
 * - Isolation: a replay has its own context records, event histories, witness log, incident store,
 *   health registry and intent list. It never publishes to the live bus, never writes a live
 *   incident, never posts a notification and never starts an enforcement action: it has no way to
 *   reach them.
 * - Determinism: one replay runs on the calling thread, one event at a time, in source order. No
 *   analyzer is throttled ([VirtualClock.FROZEN_CPU]). Two replays of the same input and selection
 *   give the same result.
 *
 * The engine keeps no state between replays, so one engine can run several replays, also at the
 * same time on different threads.
 *
 * @param parts the descriptors, cards, rules and Kotlin analyzers to run with.
 * @param scheduler the detection limits. The tick interval sets the timer resolution.
 * @param correlatorTickMs how often, in virtual time, idle groups close and gate states are read.
 */
class ReplayEngine(
    private val parts: ReplayParts,
    private val scheduler: SchedulerConfig = SchedulerConfig(),
    private val correlatorTickMs: Long = DEFAULT_CORRELATOR_TICK_MS,
) {
    init {
        require(correlatorTickMs in 1..MAX_CORRELATOR_TICK_MS) { "The correlator tick is from 1 ms to 1 hour: $correlatorTickMs" }
    }

    /**
     * Runs [source] with [selection] and returns the result. The source is read on the caller's
     * dispatcher: call it from a background dispatcher on the phone.
     *
     * @throws ReplayException when the source cannot be read or the pipeline does not settle.
     */
    suspend fun run(source: ReplaySource, selection: ReplaySelection = ReplaySelection()): ReplayResult {
        val prepared = prepare(selection)
        return ReplayRun(prepared, selection, scheduler, correlatorTickMs * NANOS_PER_MS).execute(source)
    }

    /** Loads and compiles what [selection] runs. Never throws for bad data: problems go into the result. */
    internal fun prepare(selection: ReplaySelection): PreparedReplay {
        val problems = ProblemList()
        parts.loadProblems.forEach(problems::add)
        val fields = ContractEventFields()
        val table = ContextFieldTable(fields)
        val metrics = BaselineMetricNames.read(parts.baselineConfig)
        if (metrics.isEmpty()) problems.add("No baseline metric names were read, so guards that name a metric do not compile.")
        val compiler = AnalyzerCompiler(fields.schema(metrics, table.types))
        val kotlin = try {
            parts.kotlinAnalyzers()
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            problems.add("The Kotlin analyzers could not be made: ${e.message ?: e.javaClass.simpleName}")
            emptyMap()
        }
        val loaded = DescriptorLoader(parts.analyzers, compiler).load(kotlin)
        loaded.listingError?.let { problems.add("The analyzer descriptors could not be listed: $it") }
        for (rejected in loaded.rejected) {
            problems.add("Analyzer descriptor ${rejected.source} was rejected: ${rejected.messages.take(MESSAGES_PER_FILE).joinToString("; ")}")
        }
        if (loaded.notBuilt.isNotEmpty()) problems.add("Kotlin analyzers not given to the replay, not run: ${loaded.notBuilt.joinToString()}")
        if (loaded.unboundKotlin.isNotEmpty()) problems.add("Kotlin analyzers that no descriptor names: ${loaded.unboundKotlin.joinToString()}")

        val selected = select(selection.analyzers, loaded.analyzers, compiler, kotlin, problems)
        val active = selected.sortedBy { it.id }

        val cards = IncidentTypeCardLoader.load(parts.cardFiles())
        cards.errors.forEach { problems.add("Incident-type card problem: $it") }
        val rules = CorrelationRuleLoader.load(parts.ruleFiles())
        rules.errors.forEach { problems.add("Correlation rule problem: $it") }
        // The index keeps the last descriptor of each ID and version, so the running ones (archived
        // versions) come last and win over the installed ones.
        val descriptors: List<AnalyzerDescriptor> = (loaded.analyzers + active).map { it.descriptor }
        val inputs = CorrelationInputs(DescriptorIndex.of(descriptors), cards.cards, problem = null, rules = rules.rules)
        return PreparedReplay(fields, table, active, inputs, problems)
    }

    /** The analyzers of [pins], or every loaded analyzer when [pins] is empty. */
    private fun select(
        pins: List<AnalyzerPin>,
        loaded: List<CompiledAnalyzer>,
        compiler: AnalyzerCompiler,
        kotlin: Map<String, Analyzer>,
        problems: ProblemList,
    ): List<CompiledAnalyzer> {
        if (pins.isEmpty()) return loaded
        val byId = loaded.associateBy { it.id }
        return pins.mapNotNull { pin ->
            val installed = byId[pin.id]
            val wanted = pin.version
            when {
                installed != null && (wanted == null || installed.descriptor.version == wanted) -> installed
                wanted != null -> archived(pin.id, wanted, compiler, kotlin, problems)
                else -> {
                    problems.add("Analyzer ${pin.id} is not installed or did not load.")
                    null
                }
            }
        }
    }

    private fun archived(
        id: String,
        version: Int,
        compiler: AnalyzerCompiler,
        kotlin: Map<String, Analyzer>,
        problems: ProblemList,
    ): CompiledAnalyzer? {
        val text = try {
            parts.archivedDescriptor(id, version)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            null
        } ?: return null.also { problems.add("Analyzer $id@$version is not in the descriptor archive.") }
        val descriptor = try {
            AnalyzerDescriptorYaml.decode(text)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            return null.also { problems.add("The archived descriptor $id@$version does not decode: ${e.message}") }
        }
        if (descriptor.id != id || descriptor.version != version) {
            problems.add("The archive gave ${descriptor.id}@${descriptor.version} for $id@$version.")
            return null
        }
        return when (val result = compiler.compile(descriptor, "archive:$id@$version", kotlin)) {
            is CompileResult.Ok -> result.analyzer
            is CompileResult.Failed -> null.also {
                problems.add("The archived descriptor $id@$version does not compile: ${result.problems.take(MESSAGES_PER_FILE)}")
            }
        }
    }

    private companion object {
        const val NANOS_PER_MS: Long = 1_000_000L
        const val MAX_CORRELATOR_TICK_MS: Long = 60L * 60L * 1_000L

        /** The step of the virtual clock between two correlator runs. It is the replay's own time step, not a timer. */
        const val DEFAULT_CORRELATOR_TICK_MS: Long = 30_000L
        const val MESSAGES_PER_FILE = 3
    }
}

/** What one replay runs, after load and compile. */
internal class PreparedReplay(
    val fields: ContractEventFields,
    val table: ContextFieldTable,
    val analyzers: List<CompiledAnalyzer>,
    val correlation: CorrelationInputs,
    val problems: ProblemList,
)

/** The problems of one replay: at most [MAX] texts, then one line with the number left out. */
internal class ProblemList {
    private val texts = ArrayList<String>()
    private var more = 0L

    fun add(text: String) {
        if (texts.size < MAX) texts += text else more++
    }

    fun toList(): List<String> = if (more == 0L) texts.toList() else texts + "And $more more problems."

    private companion object {
        const val MAX = 200
    }
}
