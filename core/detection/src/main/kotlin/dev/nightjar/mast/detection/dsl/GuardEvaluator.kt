package dev.nightjar.mast.detection.dsl

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.Binary
import dev.nightjar.mast.core.api.analyzer.descriptor.BooleanLiteral
import dev.nightjar.mast.core.api.analyzer.descriptor.Call
import dev.nightjar.mast.core.api.analyzer.descriptor.DurationLiteral
import dev.nightjar.mast.core.api.analyzer.descriptor.EnumLiteral
import dev.nightjar.mast.core.api.analyzer.descriptor.FieldRef
import dev.nightjar.mast.core.api.analyzer.descriptor.FieldScope
import dev.nightjar.mast.core.api.analyzer.descriptor.GuardFunction
import dev.nightjar.mast.core.api.analyzer.descriptor.GuardNode
import dev.nightjar.mast.core.api.analyzer.descriptor.GuardOperator
import dev.nightjar.mast.core.api.analyzer.descriptor.MetricRef
import dev.nightjar.mast.core.api.analyzer.descriptor.Not
import dev.nightjar.mast.core.api.analyzer.descriptor.NumberLiteral
import dev.nightjar.mast.core.api.analyzer.descriptor.StringLiteral
import dev.nightjar.mast.core.api.analyzer.descriptor.Ternary
import dev.nightjar.mast.core.api.analyzer.descriptor.TypeRef
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import kotlin.coroutines.cancellation.CancellationException

/**
 * The result of a boolean guard.
 *
 * @property value True or false, or null when the result is unknown (unknown context) or the
 *   evaluation stopped.
 * @property stop Why the evaluation stopped early, or null when it finished.
 * @property steps The number of steps the evaluation used.
 */
data class GuardResult(val value: Boolean?, val stop: GuardStop?, val steps: Int) {
    /** True only when the guard is known to be true. Unknown and stopped results are false. */
    val passed: Boolean
        get() = value == true
}

/**
 * What [GuardEvaluator.evaluateSeverity] gives when a condition of the severity is unknown.
 */
enum class UnknownSeverityPolicy {
    /** No severity: [SeverityResult.severity] is null. */
    NO_SEVERITY,

    /**
     * The lowest severity that the expression can give (INFO before LOW before HIGH), with
     * [SeverityResult.fromUnknown] set. An unknown condition never raises the severity.
     */
    LOWEST_LEAF,
}

/**
 * The result of an emit severity.
 *
 * @property severity The severity. It is null when the evaluation stopped, or when a condition is
 *   unknown and the policy is [UnknownSeverityPolicy.NO_SEVERITY].
 * @property stop Why the evaluation stopped early, or null when it finished. A stopped evaluation
 *   never has a severity, whatever the policy.
 * @property steps The number of steps the evaluation used.
 * @property fromUnknown True when a condition was unknown. Then [severity] is the lowest leaf
 *   ([UnknownSeverityPolicy.LOWEST_LEAF]) or null ([UnknownSeverityPolicy.NO_SEVERITY]).
 */
data class SeverityResult(
    val severity: RawSeverity?,
    val stop: GuardStop?,
    val steps: Int,
    val fromUnknown: Boolean = false,
)

/**
 * Evaluates compiled guards and severities against a [GuardContext].
 *
 * The evaluation is total: it never throws for any expression, context or value, except to pass
 * on a [CancellationException] from the context. Unknown context values follow three-valued logic
 * ([GuardValue.Unknown]), and an unknown guard does not pass. Each evaluation is bounded twice:
 * by [stepLimit] (one step per node visit) and by a time budget. When either limit is reached the
 * evaluation stops, the result is unknown (not passed, no severity) and the matching counter in
 * [counters] goes up.
 *
 * One-time process costs (class loading, the first compile of a code path, the first reflective
 * field read) do not count against the time budget. The first evaluations in a cold process pay
 * them at different steps: a try stops at the first cold step, the next try passes it and can stop
 * at the next cold step. So a time-budget stop gets a new try with a fresh start time, and more
 * tries follow while each try gets further (more steps) than the try before. Each one-time cost is
 * paid once, so a cold start always gets further. A try that does not get further is final: the
 * guard is slow every time, and the result is unknown. There are at most [MAX_TIME_TRIES] tries,
 * so the worst case of one call is that many budgets. Only the final stop is counted. The
 * evaluator has no state of its own, so one instance can serve many threads.
 *
 * @param counters The counters for stops and context errors.
 * @param stepLimit The largest number of steps of one evaluation. At least 1.
 * @param nanoTime The monotonic clock, in nanoseconds.
 */
class GuardEvaluator(
    private val counters: GuardCounters = GuardCounters(),
    private val stepLimit: Int = DEFAULT_STEP_LIMIT,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    init {
        require(stepLimit >= 1) { "The step limit must be 1 or more." }
    }

    /**
     * Evaluates [guard].
     *
     * @param budgetMs The time budget of this evaluation in milliseconds, usually the descriptor
     *   `budget_ms`. Values out of 1 to [AnalyzerDescriptor.MAX_BUDGET_MS] are moved into that range.
     */
    fun evaluate(
        guard: CompiledGuard,
        context: GuardContext,
        budgetMs: Int = AnalyzerDescriptor.DEFAULT_BUDGET_MS,
    ): GuardResult {
        val result = withColdStartTries({ it.stop }, { it.steps }) { evaluateOnce(guard, context, budgetMs) }
        result.stop?.let { counters.recordStop(it) }
        return result
    }

    /**
     * Runs [once] until it gives no time-budget stop, a try does not get further than the try
     * before, or [MAX_TIME_TRIES] tries are done. The second try always runs, because the first
     * try can stop at its first step. Gives the last result.
     */
    private inline fun <R> withColdStartTries(stopOf: (R) -> GuardStop?, stepsOf: (R) -> Int, once: () -> R): R {
        var result = once()
        var tries = 1
        var gotFurther = true
        while (stopOf(result) == GuardStop.TIME_BUDGET && gotFurther && tries < MAX_TIME_TRIES) {
            val next = once()
            tries++
            gotFurther = stepsOf(next) > stepsOf(result)
            result = next
        }
        return result
    }

    private fun evaluateOnce(guard: CompiledGuard, context: GuardContext, budgetMs: Int): GuardResult {
        val run = Run(context, budgetMs)
        return try {
            val value = run.bool(guard.expr.root)
            GuardResult(value, null, run.steps)
        } catch (stop: Stop) {
            GuardResult(null, stop.reason, run.steps)
        }
    }

    /**
     * Evaluates [severity]. A fixed severity needs no steps.
     *
     * @param budgetMs As for [evaluate].
     * @param unknown What to give when a condition is unknown. The runtime uses
     *   [UnknownSeverityPolicy.LOWEST_LEAF] for findings, so an unknown context can lower a
     *   severity but never raise it.
     */
    fun evaluateSeverity(
        severity: CompiledSeverity,
        context: GuardContext,
        budgetMs: Int = AnalyzerDescriptor.DEFAULT_BUDGET_MS,
        unknown: UnknownSeverityPolicy = UnknownSeverityPolicy.NO_SEVERITY,
    ): SeverityResult = when (severity) {
        is CompiledSeverity.Fixed -> SeverityResult(severity.severity, null, 0)
        is CompiledSeverity.Expression -> {
            // More tries after a time-budget stop, as in [evaluate].
            val result = withColdStartTries({ it.stop }, { it.steps }) {
                severityOnce(severity, context, budgetMs, unknown)
            }
            result.stop?.let { counters.recordStop(it) }
            result
        }
    }

    private fun severityOnce(
        severity: CompiledSeverity.Expression,
        context: GuardContext,
        budgetMs: Int,
        unknown: UnknownSeverityPolicy,
    ): SeverityResult {
        val run = Run(context, budgetMs)
        return try {
            val picked = run.severity(severity.expr.root)
            when {
                picked != null -> SeverityResult(picked, null, run.steps)
                unknown == UnknownSeverityPolicy.LOWEST_LEAF ->
                    SeverityResult(lowest(severity.leaves), null, run.steps, fromUnknown = true)
                else -> SeverityResult(null, null, run.steps, fromUnknown = true)
            }
        } catch (stop: Stop) {
            SeverityResult(null, stop.reason, run.steps)
        }
    }

    /** Stops one evaluation. It never leaves this class. */
    private class Stop(val reason: GuardStop) : RuntimeException(null, null, false, false)

    /** The state of one evaluation. The tree has depth 16 at most, so the recursion stays shallow. */
    private inner class Run(private val context: GuardContext, budgetMs: Int) {
        private val start = nanoTime()
        private val budgetNanos = budgetMs.coerceIn(1, AnalyzerDescriptor.MAX_BUDGET_MS).toLong() * NANOS_PER_MS
        var steps = 0
            private set

        fun bool(node: GuardNode): Boolean? = (value(node) as? GuardValue.Bool)?.value

        fun severity(node: GuardNode): RawSeverity? {
            step()
            return when (node) {
                is EnumLiteral -> SEVERITIES[node.name]
                is Ternary -> when (bool(node.condition)) {
                    true -> severity(node.ifTrue)
                    false -> severity(node.ifFalse)
                    null -> null
                }
                else -> null
            }
        }

        private fun value(node: GuardNode): GuardValue {
            step()
            return when (node) {
                is NumberLiteral -> GuardValue.ofNumber(node.value)
                is StringLiteral -> GuardValue.Text(node.value)
                is BooleanLiteral -> GuardValue.of(node.value)
                is DurationLiteral -> GuardValue.Span(node.value)
                is EnumLiteral -> GuardValue.Constant(node.name)
                is FieldRef -> ask {
                    when (node.scope) {
                        FieldScope.EVENT -> context.eventField(node.path)
                        FieldScope.CTX -> context.contextField(node.path)
                    }
                }.let { known(it) }
                is TypeRef, is MetricRef -> GuardValue.Unknown
                is Call -> call(node)
                is Not -> when (val operand = bool(node.operand)) {
                    null -> GuardValue.Unknown
                    else -> GuardValue.of(!operand)
                }
                is Binary -> binary(node)
                is Ternary -> when (bool(node.condition)) {
                    true -> value(node.ifTrue)
                    false -> value(node.ifFalse)
                    null -> GuardValue.Unknown
                }
            }
        }

        private fun binary(node: Binary): GuardValue = when (node.operator) {
            GuardOperator.AND -> {
                val left = bool(node.left)
                if (left == false) {
                    GuardValue.of(false)
                } else {
                    val right = bool(node.right)
                    when {
                        right == false -> GuardValue.of(false)
                        left == true && right == true -> GuardValue.of(true)
                        else -> GuardValue.Unknown
                    }
                }
            }
            GuardOperator.OR -> {
                val left = bool(node.left)
                if (left == true) {
                    GuardValue.of(true)
                } else {
                    val right = bool(node.right)
                    when {
                        right == true -> GuardValue.of(true)
                        left == false && right == false -> GuardValue.of(false)
                        else -> GuardValue.Unknown
                    }
                }
            }
            GuardOperator.EQUAL -> GuardValue.ofNullable(equal(value(node.left), value(node.right)))
            GuardOperator.NOT_EQUAL -> GuardValue.ofNullable(equal(value(node.left), value(node.right))?.not())
            GuardOperator.LESS -> GuardValue.ofNullable(compare(value(node.left), value(node.right))?.let { it < 0 })
            GuardOperator.LESS_OR_EQUAL ->
                GuardValue.ofNullable(compare(value(node.left), value(node.right))?.let { it <= 0 })
            GuardOperator.GREATER -> GuardValue.ofNullable(compare(value(node.left), value(node.right))?.let { it > 0 })
            GuardOperator.GREATER_OR_EQUAL ->
                GuardValue.ofNullable(compare(value(node.left), value(node.right))?.let { it >= 0 })
        }

        private fun call(node: Call): GuardValue {
            val args = node.arguments
            return when (node.function) {
                GuardFunction.SEEN -> {
                    val type = (args.getOrNull(0) as? TypeRef)?.name ?: return GuardValue.Unknown
                    val window = when (val second = args.getOrNull(1)) {
                        null -> null
                        is DurationLiteral -> second.value
                        else -> return GuardValue.Unknown
                    }
                    GuardValue.ofNullable(ask { context.seen(type, window) })
                }
                GuardFunction.COUNT -> {
                    val type = (args.getOrNull(0) as? TypeRef)?.name ?: return GuardValue.Unknown
                    val window = (args.getOrNull(1) as? DurationLiteral)?.value ?: return GuardValue.Unknown
                    val count = ask { context.count(type, window) }
                    if (count == null || count < 0) GuardValue.Unknown else GuardValue.Num(count.toDouble())
                }
                GuardFunction.HOME_PLMN -> {
                    val field = args.getOrNull(0) as? FieldRef ?: return GuardValue.Unknown
                    GuardValue.ofNullable(ask { context.homePlmn(field.scope, field.path) })
                }
                GuardFunction.RECENT_LONG_DISCONNECT -> {
                    val minutes = wholeNumber(args.getOrNull(0)) ?: return GuardValue.Unknown
                    GuardValue.ofNullable(ask { context.recentLongDisconnect(minutes) })
                }
                GuardFunction.SELF_INDUCED_NET_TYPE_CHANGE -> {
                    val seconds = wholeNumber(args.getOrNull(0)) ?: return GuardValue.Unknown
                    GuardValue.ofNullable(ask { context.selfInducedNetTypeChange(seconds) })
                }
                GuardFunction.HOME_NETWORK -> GuardValue.ofNullable(ask { context.homeNetwork() })
                GuardFunction.ROAMING -> GuardValue.ofNullable(ask { context.roaming() })
                GuardFunction.TWO_G_NORMAL_HERE -> GuardValue.ofNullable(ask { context.twoGNormalHere() })
                GuardFunction.FAMILIAR_AREA -> GuardValue.ofNullable(ask { context.familiarArea() })
                GuardFunction.ATTACH_WINDOW -> GuardValue.ofNullable(ask { context.attachWindow() })
                GuardFunction.SECURITY_STATE -> when (val state = known(ask { context.securityState() })) {
                    is GuardValue.Constant -> state
                    else -> GuardValue.Unknown
                }
                GuardFunction.BASELINE_TAIL, GuardFunction.BASELINE_RATIO -> {
                    val metric = (args.getOrNull(0) as? MetricRef)?.name ?: return GuardValue.Unknown
                    val argument = args.getOrNull(1) ?: return GuardValue.Unknown
                    val x = (value(argument) as? GuardValue.Num)?.value ?: return GuardValue.Unknown
                    if (x.isNaN()) return GuardValue.Unknown
                    val result = ask {
                        if (node.function == GuardFunction.BASELINE_TAIL) {
                            context.baselineTail(metric, x)
                        } else {
                            context.baselineRatio(metric, x)
                        }
                    }
                    GuardValue.ofNumber(result)
                }
            }
        }

        /**
         * Calls the context. A thrown exception counts as a context error and gives null. A
         * cancellation passes on. The time budget is checked after every call.
         */
        private inline fun <T> ask(block: () -> T?): T? {
            val result = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                counters.recordContextError()
                null
            }
            checkTime()
            return result
        }

        private fun step() {
            steps++
            if (steps > stepLimit) throw Stop(GuardStop.STEP_LIMIT)
            checkTime()
        }

        // The difference of two nanoTime readings is correct even when the clock wraps.
        private fun checkTime() {
            if (nanoTime() - start > budgetNanos) throw Stop(GuardStop.TIME_BUDGET)
        }
    }

    companion object {
        /** The step limit of one evaluation. */
        const val DEFAULT_STEP_LIMIT: Int = 1000

        /** The most tries of one evaluation after time-budget stops, the first try included. */
        const val MAX_TIME_TRIES: Int = 6

        private const val NANOS_PER_MS = 1_000_000L

        private val SEVERITIES: Map<String, RawSeverity> = RawSeverity.entries.associateBy { it.name }

        /**
         * A context value as the evaluator uses it. Null, NaN, and an enum constant that is blank
         * or the protobuf zero value (`UNKNOWN`, `UNSPECIFIED`, `<PREFIX>_UNSPECIFIED`) become
         * [GuardValue.Unknown], so an unknown value never compares as a known one.
         */
        internal fun known(value: GuardValue?): GuardValue = when (value) {
            null -> GuardValue.Unknown
            is GuardValue.Num -> if (value.value.isNaN()) GuardValue.Unknown else value
            is GuardValue.Constant ->
                if (value.name.endsWith("_UNSPECIFIED") || shortEnumName(value.name, "") == null) {
                    GuardValue.Unknown
                } else {
                    value
                }
            else -> value
        }

        /** The lowest of [leaves]: INFO before LOW before HIGH. Null only for an empty set. */
        internal fun lowest(leaves: Set<RawSeverity>): RawSeverity? = leaves.minByOrNull { rank(it) }

        private fun rank(severity: RawSeverity): Int = when (severity) {
            RawSeverity.INFO -> 0
            RawSeverity.LOW -> 1
            RawSeverity.HIGH -> 2
        }

        /** Whether two values are equal, or null when that is unknown. */
        internal fun equal(left: GuardValue, right: GuardValue): Boolean? = when {
            left is GuardValue.Num && right is GuardValue.Num ->
                if (left.value.isNaN() || right.value.isNaN()) null else left.value == right.value
            left is GuardValue.Text && right is GuardValue.Text -> left.value == right.value
            left is GuardValue.Bool && right is GuardValue.Bool -> left.value == right.value
            left is GuardValue.Span && right is GuardValue.Span -> left.value == right.value
            left is GuardValue.Constant && right is GuardValue.Constant -> left.name == right.name
            else -> null
        }

        /** The order of two values (negative, zero or positive), or null when that is unknown. */
        internal fun compare(left: GuardValue, right: GuardValue): Int? = when {
            left is GuardValue.Num && right is GuardValue.Num -> {
                val a = left.value
                val b = right.value
                // Plain comparisons, so that -0.0 equals 0.0 and NaN is unknown.
                when {
                    a.isNaN() || b.isNaN() -> null
                    a < b -> -1
                    a > b -> 1
                    else -> 0
                }
            }
            left is GuardValue.Span && right is GuardValue.Span -> left.value.compareTo(right.value)
            else -> null
        }

        private fun wholeNumber(node: GuardNode?): Long? {
            val value = (node as? NumberLiteral)?.value ?: return null
            // NaN fails every comparison, so it is not whole.
            val inRange = value >= 1.0 && value <= Long.MAX_VALUE.toDouble()
            if (!inRange || value != Math.floor(value)) return null
            return value.toLong()
        }
    }
}
