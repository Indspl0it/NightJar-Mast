package dev.nightjar.mast.detection.runtime.compile

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.descriptor.After
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.detection.dsl.DescriptorGuards
import dev.nightjar.mast.detection.dsl.GuardEvaluator
import dev.nightjar.mast.detection.dsl.GuardSchema

/**
 * One reason why a descriptor was rejected.
 *
 * @property path The YAML path of the field, for example `transitions[1].if`. Empty when the
 *   problem is about the whole file.
 * @property message What is wrong.
 */
data class LoadProblem(val path: String, val message: String) {
    override fun toString(): String = if (path.isEmpty()) message else "$path: $message"
}

/** The result of [AnalyzerCompiler.compile]. */
sealed interface CompileResult {
    /** The descriptor compiled. */
    data class Ok(val analyzer: CompiledAnalyzer) : CompileResult

    /** The descriptor did not compile. [problems] is in descriptor order and never empty. */
    data class Failed(val problems: List<LoadProblem>) : CompileResult
}

/**
 * Turns a decoded and checked descriptor into a [CompiledAnalyzer].
 *
 * A descriptor with `implementation: kotlin:<class>` binds to the Hilt map entry with the same
 * ID. Every other descriptor is declarative: its guards and severities are compiled with the
 * shared guard compiler ([DescriptorGuards.compile]), and the matcher of its kind is built. The
 * descriptor format has declarative fields only for the `sequence`, `signature` and `rate` kinds,
 * so a `consistency` or `health` analyzer must have a Kotlin implementation.
 *
 * The compiler never throws for a bad descriptor. It returns every problem with its YAML path.
 *
 * @param schema The names and types that guards may use.
 * @param evaluator The guard evaluator that the matchers use. It has no state, so one instance is
 *   shared.
 */
class AnalyzerCompiler(
    private val schema: GuardSchema,
    private val evaluator: GuardEvaluator = GuardEvaluator(),
) {
    /**
     * Compiles [descriptor].
     *
     * @param source The name of the file the descriptor came from.
     * @param kotlinAnalyzers The Kotlin analyzers, keyed by descriptor ID.
     */
    fun compile(
        descriptor: AnalyzerDescriptor,
        source: String,
        kotlinAnalyzers: Map<String, Analyzer>,
    ): CompileResult {
        val bound = kotlinAnalyzers[descriptor.id]
        val className = descriptor.kotlinClassName
        if (className != null) return bindKotlin(descriptor, source, className, bound)
        if (bound != null) {
            return failed(
                "implementation",
                "A Kotlin analyzer is bound for the ID \"${descriptor.id}\", but the descriptor has no implementation. " +
                    "Add implementation: kotlin:${bound.javaClass.name} or remove the binding.",
            )
        }
        return when (descriptor.kind) {
            AnalyzerKind.SEQUENCE, AnalyzerKind.SIGNATURE, AnalyzerKind.RATE -> compileDeclarative(descriptor, source)
            AnalyzerKind.CONSISTENCY, AnalyzerKind.HEALTH -> failed(
                "implementation",
                "A ${descriptor.kind.name.lowercase()} analyzer needs implementation: kotlin:<class>. " +
                    "The descriptor format has no declarative fields for this kind.",
            )
        }
    }

    private fun bindKotlin(
        descriptor: AnalyzerDescriptor,
        source: String,
        className: String,
        bound: Analyzer?,
    ): CompileResult {
        if (bound == null) {
            return failed("implementation", "No Kotlin analyzer is bound for the ID \"${descriptor.id}\" (expected $className).")
        }
        val problems = mutableListOf<LoadProblem>()
        val actualClass = bound.javaClass.name
        if (actualClass != className) {
            problems += LoadProblem("implementation", "The analyzer bound for \"${descriptor.id}\" is $actualClass, not $className.")
        }
        // A Kotlin analyzer that throws from its own descriptor is a broken binding, not a crash.
        val own = try {
            bound.descriptor
        } catch (e: RuntimeException) {
            problems += LoadProblem("implementation", "The analyzer $actualClass failed to give its descriptor: ${e.message}")
            null
        }
        if (own != null) {
            if (own.id != descriptor.id) {
                problems += LoadProblem("id", "The analyzer $actualClass has the descriptor ID \"${own.id}\", not \"${descriptor.id}\".")
            }
            if (own.version != descriptor.version) {
                problems += LoadProblem("version", "The analyzer $actualClass is version ${own.version}, but the file is version ${descriptor.version}.")
            }
        }
        return if (problems.isEmpty()) CompileResult.Ok(CompiledKotlin(descriptor, source, bound)) else CompileResult.Failed(problems)
    }

    private fun compileDeclarative(descriptor: AnalyzerDescriptor, source: String): CompileResult {
        val limits = limitProblems(descriptor)
        if (limits.isNotEmpty()) return CompileResult.Failed(limits)
        val guards = when (val result = DescriptorGuards.compile(descriptor, schema)) {
            is DescriptorGuards.Result.Ok -> result.guards
            is DescriptorGuards.Result.Failed -> return CompileResult.Failed(
                result.problems.map { LoadProblem(it.path, it.error.toString()) },
            )
        }
        val consumes = descriptor.consumes.toSet()
        val budget = descriptor.budgetMs
        return when (descriptor.kind) {
            AnalyzerKind.SEQUENCE -> {
                val stateIndex = descriptor.states.withIndex().associate { (i, name) -> name to i }
                val transitions = descriptor.transitions.mapIndexed { i, t ->
                    val after = t.after
                    CompiledTransition(
                        index = i,
                        // The descriptor rules checked that both states exist.
                        from = stateIndex[t.from] ?: return missingState("transitions[$i].from", t.from),
                        to = stateIndex[t.to] ?: return missingState("transitions[$i].to", t.to),
                        event = t.event,
                        guard = guards.transitionGuards.getOrNull(i),
                        afterEvents = (after as? After.Events)?.count,
                        afterNs = (after as? After.Elapsed)?.let { SequenceMatcher.nanosOf(it.duration) },
                        reason = t.emit?.reason,
                        severity = guards.transitionSeverities.getOrNull(i),
                    )
                }
                val matcher = SequenceMatcher(descriptor.states, transitions, evaluator, budget, consumes)
                CompileResult.Ok(CompiledSequence(descriptor, source, matcher))
            }
            AnalyzerKind.SIGNATURE -> {
                val predicate = guards.predicate ?: return failed("predicate", "A signature analyzer needs a predicate.")
                val emit = descriptor.emit ?: return failed("emit", "A signature analyzer needs emit.")
                val severity = guards.emitSeverity ?: return failed("emit.severity", "The emit has no severity.")
                val matcher = SignatureMatcher(predicate, emit.reason, severity, consumes, evaluator, budget)
                CompileResult.Ok(CompiledSignature(descriptor, source, matcher))
            }
            AnalyzerKind.RATE -> {
                val spec = descriptor.rateSpec ?: return failed("metric", "A rate analyzer needs metric, baseline, test and threshold.")
                val emit = descriptor.emit ?: return failed("emit", "A rate analyzer needs emit.")
                val severity = guards.emitSeverity ?: return failed("emit.severity", "The emit has no severity.")
                // A baseline that is not learned yet is not an error. The test is unknown until it is.
                val matcher = RateMatcher(spec, emit.reason, severity, evaluator, budget)
                CompileResult.Ok(CompiledRate(descriptor, source, matcher))
            }
            AnalyzerKind.CONSISTENCY, AnalyzerKind.HEALTH -> failed(
                "implementation",
                "A ${descriptor.kind.name.lowercase()} analyzer needs implementation: kotlin:<class>.",
            )
        }
    }

    // Size limits of a declarative analyzer. They bound the index and the work of one event.
    private fun limitProblems(descriptor: AnalyzerDescriptor): List<LoadProblem> {
        val problems = mutableListOf<LoadProblem>()
        if (descriptor.states.size > MAX_STATES) {
            problems += LoadProblem("states", "A sequence analyzer has at most $MAX_STATES states, not ${descriptor.states.size}.")
        }
        if (descriptor.transitions.size > MAX_TRANSITIONS) {
            problems += LoadProblem(
                "transitions",
                "A sequence analyzer has at most $MAX_TRANSITIONS transitions, not ${descriptor.transitions.size}.",
            )
        }
        return problems
    }

    private fun missingState(path: String, name: String): CompileResult = failed(path, "\"$name\" is not in states.")

    private fun failed(path: String, message: String): CompileResult = CompileResult.Failed(listOf(LoadProblem(path, message)))

    companion object {
        /** The most states of a declarative sequence analyzer. */
        const val MAX_STATES: Int = 64

        /** The most transitions of a declarative sequence analyzer. */
        const val MAX_TRANSITIONS: Int = 256
    }
}
