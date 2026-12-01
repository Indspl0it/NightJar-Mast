package dev.nightjar.mast.detection.runtime.compile

import dev.nightjar.mast.detection.dsl.CompiledGuard
import dev.nightjar.mast.detection.dsl.CompiledSeverity
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardEvaluator

/**
 * The predicate of a signature analyzer and its emit. The predicate looks at one event. It can
 * look at a short list of earlier events through `seen(Type, window)` and `count(Type, window)`.
 *
 * The matcher has no state. One instance serves every SIM and thread.
 */
class SignatureMatcher internal constructor(
    private val predicate: CompiledGuard,
    private val reason: String,
    private val severity: CompiledSeverity,
    private val consumes: Set<String>,
    private val evaluator: GuardEvaluator,
    private val budgetMs: Int,
) {
    /**
     * Returns the finding for one event of type [eventType], or null when the analyzer does not
     * consume that type or the predicate is not true. An unknown or stopped predicate is not true,
     * so it makes no finding.
     *
     * @param context What the predicate and the severity read. It holds the current event.
     */
    fun onEvent(eventType: String, context: GuardContext): Emission? {
        if (eventType !in consumes) return null
        if (!evaluator.evaluate(predicate, context, budgetMs).passed) return null
        return emissionOf(reason, severity, null, context, evaluator, budgetMs)
    }
}
