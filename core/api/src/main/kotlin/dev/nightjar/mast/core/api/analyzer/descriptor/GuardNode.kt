package dev.nightjar.mast.core.api.analyzer.descriptor

import kotlin.time.Duration

/**
 * One node of a parsed guard expression. The grammar is `schema/guard-expr.ebnf`.
 *
 * @property position The offset of the node in the expression text, counted from 0.
 * @since apiLevel 1
 */
public sealed interface GuardNode {
    /** @since apiLevel 1 */
    public val position: Int
}

/**
 * A number, for example `3` or `0.25`.
 *
 * @property value The value of the number.
 * @property text The number as written.
 * @since apiLevel 1
 */
public data class NumberLiteral(
    public val value: Double,
    public val text: String,
    override val position: Int,
) : GuardNode

/**
 * A text in single or double quotes, without the quotes.
 *
 * @property value The text.
 * @since apiLevel 1
 */
public data class StringLiteral(
    public val value: String,
    override val position: Int,
) : GuardNode

/**
 * `true` or `false`.
 *
 * @property value The value.
 * @since apiLevel 1
 */
public data class BooleanLiteral(
    public val value: Boolean,
    override val position: Int,
) : GuardNode

/**
 * A duration, for example `10m`. The units are `ms`, `s`, `m`, `h` and `d`.
 *
 * @property value The duration. It is more than zero and at most [GuardExpr.MAX_DURATION].
 * @property text The duration as written.
 * @since apiLevel 1
 */
public data class DurationLiteral(
    public val value: Duration,
    public val text: String,
    override val position: Int,
) : GuardNode

/**
 * An enum constant in upper snake case, for example `IMSI` or `NR_SA`. The runtime compares it
 * with the value of an event or context field.
 *
 * @property name The constant name.
 * @since apiLevel 1
 */
public data class EnumLiteral(
    public val name: String,
    override val position: Int,
) : GuardNode

/**
 * Where a field reference reads its value.
 *
 * @property keyword The word before the first dot.
 * @since apiLevel 1
 */
public enum class FieldScope(public val keyword: String) {
    /** A field of the event that the analyzer is handling: `event.<field>`. @since apiLevel 1 */
    EVENT("event"),

    /** A field of the analyzer context: `ctx.<field>`. @since apiLevel 1 */
    CTX("ctx"),
}

/**
 * A reference to an event or context field, for example `event.identity_type` or `ctx.cell.pci`.
 *
 * @property scope Where the value comes from.
 * @property path The field names after the scope keyword, each in lower snake case. Never empty.
 * @since apiLevel 1
 */
public data class FieldRef(
    public val scope: FieldScope,
    public val path: List<String>,
    override val position: Int,
) : GuardNode

/**
 * An event type name, for example `IdentityRequested`. It occurs only as the first argument of
 * `seen` and `count`.
 *
 * @property name The event type name.
 * @since apiLevel 1
 */
public data class TypeRef(
    public val name: String,
    override val position: Int,
) : GuardNode

/**
 * A metric name in lower snake case. It occurs only as the argument of `baseline`.
 *
 * @property name The metric name.
 * @since apiLevel 1
 */
public data class MetricRef(
    public val name: String,
    override val position: Int,
) : GuardNode

/**
 * The functions that a guard expression can call. There are no other functions.
 *
 * @property signature How the function is written, for error messages and documentation.
 * @since apiLevel 1
 */
public enum class GuardFunction(public val signature: String) {
    /** True when an event of the type occurred, within the duration if given. @since apiLevel 1 */
    SEEN("seen(Type[, duration])"),

    /** The number of events of the type within the duration. @since apiLevel 1 */
    COUNT("count(Type, duration)"),

    /** True when the tower in the field belongs to the home network of the SIM. @since apiLevel 1 */
    HOME_PLMN("homePlmn(tower)"),

    /** True when the SIM is on its home network. @since apiLevel 1 */
    HOME_NETWORK("homeNetwork()"),

    /** True when the SIM is roaming. @since apiLevel 1 */
    ROAMING("roaming()"),

    /** True when the phone came back from a long disconnection within the minutes. @since apiLevel 1 */
    RECENT_LONG_DISCONNECT("recentLongDisconnect(minutes)"),

    /** True when the phone learned that 2G is normal here. @since apiLevel 1 */
    TWO_G_NORMAL_HERE("twoGNormalHere()"),

    /** True when the phone knows this area from its own history. @since apiLevel 1 */
    FAMILIAR_AREA("familiarArea()"),

    /** True in the short window after the phone attaches to the network. @since apiLevel 1 */
    ATTACH_WINDOW("attachWindow()"),

    /** The current security state of the radio link. @since apiLevel 1 */
    SECURITY_STATE("securityState()"),

    /** True when NightJar changed the network type itself within the seconds. @since apiLevel 1 */
    SELF_INDUCED_NET_TYPE_CHANGE("selfInducedNetTypeChange(seconds)"),

    /** The tail probability of the value under the learned baseline of the metric. @since apiLevel 1 */
    BASELINE_TAIL("baseline(metric).tail(x)"),

    /** The ratio of the value to the learned baseline of the metric. @since apiLevel 1 */
    BASELINE_RATIO("baseline(metric).ratio(x)"),
}

/**
 * A function call.
 *
 * The arguments follow [GuardFunction.signature]: a [TypeRef] and an optional [DurationLiteral]
 * for `seen`, a [TypeRef] and a [DurationLiteral] for `count`, a [FieldRef] for `homePlmn`, a
 * whole [NumberLiteral] for `recentLongDisconnect` and `selfInducedNetTypeChange`, and a
 * [MetricRef] and a value ([NumberLiteral] or [FieldRef]) for the two baseline functions.
 *
 * @property function The function.
 * @property arguments The arguments, in order.
 * @since apiLevel 1
 */
public data class Call(
    public val function: GuardFunction,
    public val arguments: List<GuardNode>,
    override val position: Int,
) : GuardNode

/**
 * `!` before a value.
 *
 * @property operand The value to negate.
 * @since apiLevel 1
 */
public data class Not(
    public val operand: GuardNode,
    override val position: Int,
) : GuardNode

/**
 * The binary operators of the grammar.
 *
 * @property symbol How the operator is written.
 * @since apiLevel 1
 */
public enum class GuardOperator(public val symbol: String) {
    /** @since apiLevel 1 */
    AND("&&"),

    /** @since apiLevel 1 */
    OR("||"),

    /** @since apiLevel 1 */
    EQUAL("=="),

    /** @since apiLevel 1 */
    NOT_EQUAL("!="),

    /** @since apiLevel 1 */
    LESS("<"),

    /** @since apiLevel 1 */
    LESS_OR_EQUAL("<="),

    /** @since apiLevel 1 */
    GREATER(">"),

    /** @since apiLevel 1 */
    GREATER_OR_EQUAL(">="),
}

/**
 * A boolean or comparison operation.
 *
 * @property operator The operator.
 * @property left The left operand.
 * @property right The right operand.
 * @since apiLevel 1
 */
public data class Binary(
    public val operator: GuardOperator,
    public val left: GuardNode,
    public val right: GuardNode,
    override val position: Int,
) : GuardNode

/**
 * `condition ? ifTrue : ifFalse`.
 *
 * @property condition The condition.
 * @property ifTrue The value when the condition is true.
 * @property ifFalse The value when the condition is false.
 * @since apiLevel 1
 */
public data class Ternary(
    public val condition: GuardNode,
    public val ifTrue: GuardNode,
    public val ifFalse: GuardNode,
    override val position: Int,
) : GuardNode

/**
 * The direct children of this node, in source order. A leaf node has none.
 *
 * @since apiLevel 1
 */
public fun GuardNode.children(): List<GuardNode> = when (this) {
    is Binary -> listOf(left, right)
    is Not -> listOf(operand)
    is Ternary -> listOf(condition, ifTrue, ifFalse)
    is Call -> arguments
    is NumberLiteral, is StringLiteral, is BooleanLiteral, is DurationLiteral, is EnumLiteral,
    is FieldRef, is TypeRef, is MetricRef,
    -> emptyList()
}
