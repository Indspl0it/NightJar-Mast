package dev.nightjar.mast.detection.dsl

import dev.nightjar.mast.core.api.analyzer.descriptor.EmitSeverity
import dev.nightjar.mast.core.api.analyzer.descriptor.GuardExpr
import dev.nightjar.mast.core.api.analyzer.descriptor.GuardExprException
import dev.nightjar.mast.core.api.model.detection.RawSeverity

/**
 * A boolean guard expression that passed the parser and the type checker. Only [GuardCompiler]
 * makes one.
 *
 * @property expr The parsed expression.
 */
class CompiledGuard internal constructor(val expr: GuardExpr) {
    override fun equals(other: Any?): Boolean = this === other || (other is CompiledGuard && expr == other.expr)

    override fun hashCode(): Int = expr.hashCode()

    override fun toString(): String = "CompiledGuard(${expr.source})"
}

/** An emit severity that passed the parser and the type checker. Only [GuardCompiler] makes one. */
sealed interface CompiledSeverity {
    /** Every severity that the value can give. */
    val leaves: Set<RawSeverity>

    /** A fixed severity. It needs no evaluation. */
    data class Fixed(val severity: RawSeverity) : CompiledSeverity {
        override val leaves: Set<RawSeverity>
            get() = setOf(severity)
    }

    /**
     * A severity expression: a severity constant, or a ternary whose two results are again such
     * expressions.
     */
    class Expression internal constructor(
        val expr: GuardExpr,
        override val leaves: Set<RawSeverity>,
    ) : CompiledSeverity {
        override fun equals(other: Any?): Boolean = this === other || (other is Expression && expr == other.expr)

        override fun hashCode(): Int = expr.hashCode()

        override fun toString(): String = "CompiledSeverity(${expr.source})"
    }
}

/**
 * Why an expression did not compile.
 *
 * @property source The expression text.
 * @property position The offset of the problem in [source], counted from 0.
 * @property detail What is wrong.
 */
data class GuardCompileError(val source: String, val position: Int, val detail: String) {
    override fun toString(): String = "Position $position: $detail"
}

/** The result of a compilation: the compiled value or the error. */
sealed interface GuardCompileResult<out T> {
    /** The expression compiled. */
    data class Ok<out T>(val value: T) : GuardCompileResult<T>

    /** The expression did not compile. */
    data class Failed(val error: GuardCompileError) : GuardCompileResult<Nothing>
}

/**
 * Compiles guard expressions: the reference parser in `:core:api` ([GuardExpr.parse]) checks the
 * syntax and the size limits (text length, node count, depth, nesting), then the type checker
 * checks names and types against a [GuardSchema]. The compiler never throws for a bad
 * expression. It returns [GuardCompileResult.Failed].
 */
object GuardCompiler {
    /**
     * Compiles a boolean guard (a transition `if` or a signature `predicate`).
     *
     * @param eventTypes The event types that the guard can see as `event`. Each `event.<field>`
     *   must exist with the same type in every one of them. Empty means the guard has no event
     *   (for example a transition with `after` only), so `event` fields are errors.
     */
    fun condition(text: String, schema: GuardSchema, eventTypes: Set<String>): GuardCompileResult<CompiledGuard> =
        compile(text) { expr ->
            GuardTypeChecker(schema, eventTypes).checkCondition(expr.root)
            CompiledGuard(expr)
        }

    /**
     * Compiles an emit severity. A [EmitSeverity.Fixed] value needs no parsing. A
     * [EmitSeverity.Conditional] value must be `HIGH`, `LOW` or `INFO`, or a ternary with a
     * boolean condition whose two results are again such values.
     *
     * @param eventTypes As for [condition].
     */
    fun severity(
        severity: EmitSeverity,
        schema: GuardSchema,
        eventTypes: Set<String>,
    ): GuardCompileResult<CompiledSeverity> = when (severity) {
        is EmitSeverity.Fixed -> GuardCompileResult.Ok(CompiledSeverity.Fixed(severity.severity))
        is EmitSeverity.Conditional -> compile(severity.text) { expr ->
            val leaves = GuardTypeChecker(schema, eventTypes).checkSeverity(expr.root)
            CompiledSeverity.Expression(expr, leaves)
        }
    }

    private inline fun <T> compile(text: String, build: (GuardExpr) -> T): GuardCompileResult<T> {
        val expr = try {
            GuardExpr.parse(text)
        } catch (e: GuardExprException) {
            return GuardCompileResult.Failed(GuardCompileError(text, e.position, e.detail))
        } catch (e: RuntimeException) {
            // The parser reports every problem as GuardExprException. Any other runtime error is
            // a parser fault, and the expression is still rejected, never accepted.
            return GuardCompileResult.Failed(GuardCompileError(text, 0, e.message ?: "The expression is not valid."))
        }
        return try {
            GuardCompileResult.Ok(build(expr))
        } catch (e: GuardTypeException) {
            GuardCompileResult.Failed(GuardCompileError(text, e.position, e.detail))
        } catch (e: RuntimeException) {
            // A schema that throws cannot confirm the names, so the expression is rejected.
            val reason = e.message ?: e::class.simpleName
            GuardCompileResult.Failed(GuardCompileError(text, 0, "The schema failed: $reason"))
        }
    }
}
