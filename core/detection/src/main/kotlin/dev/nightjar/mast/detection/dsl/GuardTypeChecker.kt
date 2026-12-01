package dev.nightjar.mast.detection.dsl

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

/** A type error at [position] in the expression text. It never leaves [GuardCompiler]. */
internal class GuardTypeException(val position: Int, val detail: String) : RuntimeException(detail)

/**
 * Gives a type to every node of a parsed expression and rejects the first node whose type does
 * not fit. The parser limits the tree to depth 16, so the recursion stays shallow.
 */
internal class GuardTypeChecker(
    private val schema: GuardSchema,
    private val eventTypes: Set<String>,
) {
    /** The type of a node. Enum literals have no enum type of their own until they meet one. */
    private sealed interface Checked {
        data class Of(val type: GuardType) : Checked

        /** One or more enum literals, for example both results of `c ? IMSI : IMEI`. */
        data class Literals(val names: Set<String>) : Checked
    }

    /** Checks that [root] is a boolean expression. */
    fun checkCondition(root: GuardNode) {
        val type = check(root)
        if (type != Checked.Of(GuardType.Bool)) {
            fail(root, "A guard must be true or false, but this expression is ${describe(type)}.")
        }
    }

    /** Checks that [root] is a severity expression and returns the severities it can give. */
    fun checkSeverity(root: GuardNode): Set<RawSeverity> {
        val out = LinkedHashSet<RawSeverity>()
        collectSeverities(root, out)
        return out
    }

    private fun collectSeverities(node: GuardNode, out: MutableSet<RawSeverity>) {
        when (node) {
            is EnumLiteral -> out += SEVERITIES[node.name]
                ?: fail(node, "\"${node.name}\" is not HIGH, LOW or INFO.")
            is Ternary -> {
                requireBool(node.condition, "The condition of a severity ternary")
                collectSeverities(node.ifTrue, out)
                collectSeverities(node.ifFalse, out)
            }
            else -> fail(node, "A severity expression gives HIGH, LOW or INFO in every result of its ternaries.")
        }
    }

    private fun check(node: GuardNode): Checked = when (node) {
        is NumberLiteral -> Checked.Of(GuardType.Number)
        is StringLiteral -> Checked.Of(GuardType.Text)
        is BooleanLiteral -> Checked.Of(GuardType.Bool)
        is DurationLiteral -> Checked.Of(GuardType.Span)
        is EnumLiteral -> Checked.Literals(setOf(node.name))
        is FieldRef -> {
            val type = fieldType(node)
            if (type == GuardType.Tower) {
                fail(node, "The tower field ${pathText(node)} is allowed only as the argument of homePlmn.")
            }
            Checked.Of(type)
        }
        is TypeRef -> fail(node, "An event type is allowed only as the first argument of seen or count.")
        is MetricRef -> fail(node, "A metric name is allowed only as the argument of baseline.")
        is Call -> Checked.Of(checkCall(node))
        is Not -> {
            requireBool(node.operand, "The operand of !")
            Checked.Of(GuardType.Bool)
        }
        is Binary -> {
            checkBinary(node)
            Checked.Of(GuardType.Bool)
        }
        is Ternary -> {
            requireBool(node.condition, "The condition of a ternary")
            unify(node, check(node.ifTrue), check(node.ifFalse))
        }
    }

    private fun checkBinary(node: Binary) {
        when (node.operator) {
            GuardOperator.AND, GuardOperator.OR -> {
                requireBool(node.left, "The left operand of ${node.operator.symbol}")
                requireBool(node.right, "The right operand of ${node.operator.symbol}")
            }
            GuardOperator.EQUAL, GuardOperator.NOT_EQUAL -> {
                val left = check(node.left)
                val right = check(node.right)
                comparable(node, left, right)
            }
            GuardOperator.LESS, GuardOperator.LESS_OR_EQUAL, GuardOperator.GREATER, GuardOperator.GREATER_OR_EQUAL -> {
                val left = check(node.left)
                val right = check(node.right)
                val ordered = left == right &&
                    (left == Checked.Of(GuardType.Number) || left == Checked.Of(GuardType.Span))
                if (!ordered) {
                    fail(
                        node,
                        "${node.operator.symbol} compares two numbers or two durations, " +
                            "not ${describe(left)} and ${describe(right)}.",
                    )
                }
            }
        }
    }

    private fun comparable(node: Binary, left: Checked, right: Checked) {
        val ok = when {
            left is Checked.Of && right is Checked.Of -> left.type == right.type
            // Two bare constants have no enum type to check them against.
            left is Checked.Literals && right is Checked.Literals -> fail(
                node,
                "${node.operator.symbol} cannot compare two constants. Compare a field or function with a constant.",
            )
            left is Checked.Of && right is Checked.Literals -> enumAccepts(node, left.type, right.names)
            left is Checked.Literals && right is Checked.Of -> enumAccepts(node, right.type, left.names)
            else -> false
        }
        if (!ok) {
            fail(node, "${node.operator.symbol} cannot compare ${describe(left)} with ${describe(right)}.")
        }
    }

    /** True when [type] is an enum that has every name in [names]. Fails on an unknown name. */
    private fun enumAccepts(node: GuardNode, type: GuardType, names: Set<String>): Boolean {
        if (type !is GuardType.Enum) return false
        val unknown = names.firstOrNull { it !in type.values }
        if (unknown != null) {
            fail(node, "\"$unknown\" is not a value of ${type.name}. The values are ${type.values.joinToString()}.")
        }
        return true
    }

    private fun unify(node: Ternary, a: Checked, b: Checked): Checked = when {
        a is Checked.Of && b is Checked.Of && a.type == b.type -> a
        a is Checked.Literals && b is Checked.Literals -> Checked.Literals(a.names + b.names)
        a is Checked.Of && b is Checked.Literals && enumAccepts(node, a.type, b.names) -> a
        a is Checked.Literals && b is Checked.Of && enumAccepts(node, b.type, a.names) -> b
        else -> fail(
            node,
            "The two results of a ternary must have the same type, not ${describe(a)} and ${describe(b)}.",
        )
    }

    private fun checkCall(node: Call): GuardType {
        val args = node.arguments
        return when (node.function) {
            GuardFunction.SEEN -> {
                eventTypeArgument(node, args.getOrNull(0))
                if (args.size > 1) durationArgument(node, args.getOrNull(1))
                expectArity(node, if (args.size > 1) 2 else 1)
                GuardType.Bool
            }
            GuardFunction.COUNT -> {
                eventTypeArgument(node, args.getOrNull(0))
                durationArgument(node, args.getOrNull(1))
                expectArity(node, 2)
                GuardType.Number
            }
            GuardFunction.HOME_PLMN -> {
                val field = args.getOrNull(0) as? FieldRef
                    ?: fail(node, "homePlmn needs a tower field, for example event.cell.")
                val type = fieldType(field)
                if (type != GuardType.Tower) {
                    val actual = describe(Checked.Of(type))
                    fail(field, "homePlmn needs a tower field, but ${pathText(field)} is $actual.")
                }
                expectArity(node, 1)
                GuardType.Bool
            }
            GuardFunction.RECENT_LONG_DISCONNECT, GuardFunction.SELF_INDUCED_NET_TYPE_CHANGE -> {
                wholeNumberArgument(node, args.getOrNull(0))
                expectArity(node, 1)
                GuardType.Bool
            }
            GuardFunction.HOME_NETWORK, GuardFunction.ROAMING, GuardFunction.TWO_G_NORMAL_HERE,
            GuardFunction.FAMILIAR_AREA, GuardFunction.ATTACH_WINDOW,
            -> {
                expectArity(node, 0)
                GuardType.Bool
            }
            GuardFunction.SECURITY_STATE -> {
                expectArity(node, 0)
                GuardType.SECURITY_STATE
            }
            GuardFunction.BASELINE_TAIL, GuardFunction.BASELINE_RATIO -> {
                val metric = args.getOrNull(0) as? MetricRef
                    ?: fail(node, "baseline needs a metric name.")
                if (!schema.isMetric(metric.name)) {
                    fail(metric, "Unknown metric \"${metric.name}\". It has no baseline.")
                }
                val value = args.getOrNull(1) ?: fail(node, "${node.function.signature} needs a value.")
                if (check(value) != Checked.Of(GuardType.Number)) {
                    fail(value, "The value of ${node.function.signature} must be a number.")
                }
                expectArity(node, 2)
                GuardType.Number
            }
        }
    }

    private fun eventTypeArgument(call: Call, node: GuardNode?) {
        val type = node as? TypeRef ?: fail(call, "${call.function.signature} needs an event type name.")
        if (!schema.isEventType(type.name)) fail(type, "Unknown event type \"${type.name}\".")
    }

    private fun durationArgument(call: Call, node: GuardNode?) {
        if (node !is DurationLiteral) fail(node ?: call, "${call.function.signature} needs a duration such as 10m.")
    }

    private fun wholeNumberArgument(call: Call, node: GuardNode?) {
        val number = node as? NumberLiteral
        if (number == null || number.value < 1.0 || number.value != Math.floor(number.value)) {
            fail(node ?: call, "${call.function.signature} needs a whole number of 1 or more.")
        }
    }

    private fun expectArity(call: Call, count: Int) {
        if (call.arguments.size != count) {
            fail(call, "${call.function.signature} takes $count argument(s), not ${call.arguments.size}.")
        }
    }

    private fun requireBool(node: GuardNode, what: String) {
        val type = check(node)
        if (type != Checked.Of(GuardType.Bool)) fail(node, "$what must be true or false, not ${describe(type)}.")
    }

    private fun fieldType(field: FieldRef): GuardType = when (field.scope) {
        FieldScope.CTX -> schema.contextFieldType(field.path)
            ?: fail(field, "Unknown context field ${pathText(field)}.")
        FieldScope.EVENT -> {
            if (eventTypes.isEmpty()) {
                fail(field, "This expression has no event, so ${pathText(field)} is not allowed.")
            }
            val types = eventTypes.sorted().map { eventType ->
                schema.eventFieldType(eventType, field.path)
                    ?: fail(field, "The event $eventType has no field ${pathText(field)}.")
            }
            val first = types.first()
            if (types.any { it != first }) {
                val events = eventTypes.sorted().joinToString()
                fail(field, "The field ${pathText(field)} has different types in the events $events.")
            }
            first
        }
    }

    private fun pathText(field: FieldRef): String = field.scope.keyword + "." + field.path.joinToString(".")

    private fun describe(type: Checked): String = when (type) {
        is Checked.Literals -> "the constant ${type.names.joinToString(" or ")}"
        is Checked.Of -> when (val t = type.type) {
            GuardType.Bool -> "true or false"
            GuardType.Number -> "a number"
            GuardType.Text -> "a text"
            GuardType.Span -> "a duration"
            GuardType.Tower -> "a tower"
            is GuardType.Enum -> "a ${t.name} value"
        }
    }

    private fun fail(node: GuardNode, detail: String): Nothing = throw GuardTypeException(node.position, detail)

    private companion object {
        val SEVERITIES: Map<String, RawSeverity> = RawSeverity.entries.associateBy { it.name }
    }
}
