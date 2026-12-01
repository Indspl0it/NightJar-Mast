package dev.nightjar.mast.detection.runtime.compile

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.dsl.CompiledSeverity
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardEvaluator
import dev.nightjar.mast.detection.dsl.UnknownSeverityPolicy

/**
 * An analyzer that is ready to run: its descriptor, the file it came from and a matcher that
 * the scheduler calls. Only [AnalyzerCompiler] makes one.
 */
sealed interface CompiledAnalyzer {
    /** The descriptor, as decoded and checked. */
    val descriptor: AnalyzerDescriptor

    /** The [AnalyzerAsset.name] of the descriptor file. */
    val source: String

    /** The event type names that the analyzer reads (the descriptor `consumes`). */
    val consumes: Set<String>

    /** The descriptor ID. */
    val id: String
        get() = descriptor.id

    /** True when [eventType] is an event type that the analyzer reads. */
    fun accepts(eventType: String): Boolean = eventType in consumes
}

/** A sequence analyzer that the runtime builds from its descriptor alone. */
class CompiledSequence internal constructor(
    override val descriptor: AnalyzerDescriptor,
    override val source: String,
    /** The state machine. */
    val matcher: SequenceMatcher,
) : CompiledAnalyzer {
    override val consumes: Set<String> = descriptor.consumes.toSet()
}

/** A signature analyzer that the runtime builds from its descriptor alone. */
class CompiledSignature internal constructor(
    override val descriptor: AnalyzerDescriptor,
    override val source: String,
    /** The predicate and its emit. */
    val matcher: SignatureMatcher,
) : CompiledAnalyzer {
    override val consumes: Set<String> = descriptor.consumes.toSet()
}

/** A rate analyzer that the runtime builds from its descriptor alone. */
class CompiledRate internal constructor(
    override val descriptor: AnalyzerDescriptor,
    override val source: String,
    /** The rate test and its emit. */
    val matcher: RateMatcher,
) : CompiledAnalyzer {
    override val consumes: Set<String> = descriptor.consumes.toSet()
}

/**
 * An analyzer written in Kotlin (`implementation: kotlin:<class>`). The descriptor comes from the
 * asset file, and [analyzer] is the Hilt map entry with the same ID.
 */
class CompiledKotlin internal constructor(
    override val descriptor: AnalyzerDescriptor,
    override val source: String,
    /** The Kotlin analyzer. */
    val analyzer: Analyzer,
) : CompiledAnalyzer {
    override val consumes: Set<String> = descriptor.consumes.toSet()
}

/**
 * A finding that a matcher made. The scheduler adds the provenance (SIM, cell, evidence
 * sequence numbers, gates) and makes the finding record.
 *
 * @property reason The emit reason. It is the key into the descriptor `signals`.
 * @property severity The raw severity.
 * @property severityFromUnknown True when a condition of the severity expression was unknown, or
 *   its evaluation stopped at a limit. Then [severity] is the lowest severity the expression can
 *   give, so the evidence is kept but an unknown context never raises the severity.
 * @property transitionIndex The index in the descriptor `transitions` of the transition that made
 *   the finding, or null for a signature or rate analyzer.
 */
data class Emission(
    val reason: String,
    val severity: RawSeverity,
    val severityFromUnknown: Boolean,
    val transitionIndex: Int?,
)

/** The order from the lowest severity to the highest. */
private val SEVERITY_ORDER: List<RawSeverity> = listOf(RawSeverity.INFO, RawSeverity.LOW, RawSeverity.HIGH)

/**
 * Returns the lowest severity of [leaves]. [leaves] is never empty for a compiled severity. For an
 * empty set the result is [RawSeverity.INFO], the calmest value.
 */
internal fun lowestLeaf(leaves: Set<RawSeverity>): RawSeverity =
    SEVERITY_ORDER.firstOrNull { it in leaves } ?: RawSeverity.INFO

/**
 * Evaluates an emit severity for a finding. An unknown condition gives the lowest leaf
 * ([UnknownSeverityPolicy.LOWEST_LEAF]). A stopped evaluation (step limit or time budget) also
 * gives the lowest leaf, so the evidence is still recorded calmly.
 */
internal fun emissionOf(
    reason: String,
    severity: CompiledSeverity,
    transitionIndex: Int?,
    context: GuardContext,
    evaluator: GuardEvaluator,
    budgetMs: Int,
): Emission {
    val result = evaluator.evaluateSeverity(severity, context, budgetMs, UnknownSeverityPolicy.LOWEST_LEAF)
    val picked = result.severity
    return if (picked != null) {
        Emission(reason, picked, result.fromUnknown, transitionIndex)
    } else {
        Emission(reason, lowestLeaf(severity.leaves), true, transitionIndex)
    }
}
