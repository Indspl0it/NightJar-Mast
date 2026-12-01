package dev.nightjar.mast.core.api.analyzer.descriptor

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class GuardExprTest {

    private fun error(text: String): GuardExprException =
        assertThrows(GuardExprException::class.java) { GuardExpr.parse(text) }

    private fun root(text: String): GuardNode = GuardExpr.parse(text).root

    /** A balanced tree of [leaves] `true` literals joined by `||`, in parentheses. */
    private fun balanced(leaves: Int): String =
        if (leaves == 1) "true" else "(" + balanced(leaves / 2) + " || " + balanced(leaves - leaves / 2) + ")"

    // Allowed constructs

    @Test
    fun `literals parse to their node types`() {
        assertThat(root("42")).isEqualTo(NumberLiteral(42.0, "42", 0))
        assertThat(root("-0.25")).isEqualTo(NumberLiteral(-0.25, "-0.25", 0))
        assertThat(root("'abc'")).isEqualTo(StringLiteral("abc", 0))
        assertThat(root("\"a b\"")).isEqualTo(StringLiteral("a b", 0))
        assertThat(root("''")).isEqualTo(StringLiteral("", 0))
        assertThat(root("true")).isEqualTo(BooleanLiteral(true, 0))
        assertThat(root("false")).isEqualTo(BooleanLiteral(false, 0))
        assertThat(root("10m")).isEqualTo(DurationLiteral(10.minutes, "10m", 0))
        assertThat(root("500ms")).isEqualTo(DurationLiteral(500.milliseconds, "500ms", 0))
        assertThat(root("NR_SA")).isEqualTo(EnumLiteral("NR_SA", 0))
    }

    @Test
    fun `event and ctx fields parse with their path`() {
        assertThat(root("event.identity_type")).isEqualTo(FieldRef(FieldScope.EVENT, listOf("identity_type"), 0))
        assertThat(root("ctx.cell.pci")).isEqualTo(FieldRef(FieldScope.CTX, listOf("cell", "pci"), 0))
    }

    @Test
    fun `comparison and boolean operators keep precedence`() {
        val node = root("event.a == 1 || event.b != 2 && !roaming()") as Binary
        assertThat(node.operator).isEqualTo(GuardOperator.OR)
        val right = node.right as Binary
        assertThat(right.operator).isEqualTo(GuardOperator.AND)
        assertThat(right.right).isInstanceOf(Not::class.java)
        for ((symbol, operator) in mapOf(
            "<" to GuardOperator.LESS,
            "<=" to GuardOperator.LESS_OR_EQUAL,
            ">" to GuardOperator.GREATER,
            ">=" to GuardOperator.GREATER_OR_EQUAL,
            "==" to GuardOperator.EQUAL,
            "!=" to GuardOperator.NOT_EQUAL,
        )) {
            assertThat((root("event.x $symbol 3") as Binary).operator).isEqualTo(operator)
        }
    }

    @Test
    fun `and and or associate to the left`() {
        val node = root("roaming() && homeNetwork() && attachWindow()") as Binary
        assertThat(node.left).isInstanceOf(Binary::class.java)
        assertThat(node.right).isEqualTo(Call(GuardFunction.ATTACH_WINDOW, emptyList(), 30))
    }

    @Test
    fun `the ternary operator nests to the right`() {
        val node = root("roaming() ? 1 : familiarArea() ? 2 : 3") as Ternary
        assertThat(node.condition).isEqualTo(Call(GuardFunction.ROAMING, emptyList(), 0))
        assertThat(node.ifTrue).isEqualTo(NumberLiteral(1.0, "1", 12))
        assertThat(node.ifFalse).isInstanceOf(Ternary::class.java)
    }

    @Test
    fun `parentheses group without adding a node`() {
        val expr = GuardExpr.parse("((roaming() || homeNetwork())) && familiarArea()")
        assertThat((expr.root as Binary).left).isInstanceOf(Binary::class.java)
        assertThat(expr.nodeCount).isEqualTo(5)
        assertThat(expr.depth).isEqualTo(3)
    }

    @Test
    fun `every listed function parses`() {
        val calls = mapOf(
            "seen(IdentityRequested)" to GuardFunction.SEEN,
            "seen(IdentityRequested, 10m)" to GuardFunction.SEEN,
            "count(RejectReceived, 1h)" to GuardFunction.COUNT,
            "homePlmn(event.cell)" to GuardFunction.HOME_PLMN,
            "homeNetwork()" to GuardFunction.HOME_NETWORK,
            "roaming()" to GuardFunction.ROAMING,
            "recentLongDisconnect(30)" to GuardFunction.RECENT_LONG_DISCONNECT,
            "twoGNormalHere()" to GuardFunction.TWO_G_NORMAL_HERE,
            "familiarArea()" to GuardFunction.FAMILIAR_AREA,
            "attachWindow()" to GuardFunction.ATTACH_WINDOW,
            "securityState()" to GuardFunction.SECURITY_STATE,
            "selfInducedNetTypeChange(120)" to GuardFunction.SELF_INDUCED_NET_TYPE_CHANGE,
            "baseline(rejects_per_hour).tail(event.count)" to GuardFunction.BASELINE_TAIL,
            "baseline(rejects_per_hour).ratio(3)" to GuardFunction.BASELINE_RATIO,
        )
        for ((text, function) in calls) {
            assertThat((root(text) as Call).function).isEqualTo(function)
        }
        assertThat(calls.values.toSet()).isEqualTo(GuardFunction.entries.toSet())
    }

    @Test
    fun `function arguments have the documented node types`() {
        val seen = root("seen(IdentityRequested, 2d)") as Call
        assertThat(seen.arguments).containsExactly(
            TypeRef("IdentityRequested", 5),
            DurationLiteral(2.days, "2d", 24),
        ).inOrder()
        val baseline = root("baseline(rejects_per_hour).tail(0.01)") as Call
        assertThat(baseline.arguments).containsExactly(
            MetricRef("rejects_per_hour", 9),
            NumberLiteral(0.01, "0.01", 32),
        ).inOrder()
        assertThat(GuardExpr.parse("baseline(rejects_per_hour).tail(0.01)").nodeCount).isEqualTo(3)
    }

    @Test
    fun `whitespace and line breaks between tokens are allowed`() {
        val expr = GuardExpr.parse("  event.a ==\n\t1\r\n")
        assertThat(expr.root).isInstanceOf(Binary::class.java)
    }

    @Test
    fun `the security state comparison of a typical guard parses`() {
        val expr = GuardExpr.parse(
            "event.identity_type == IMSI && securityState() == NONE && !attachWindow() " +
                "&& !selfInducedNetTypeChange(60) ? true : count(IdentityRequested, 5m) >= 3",
        )
        assertThat(expr.root).isInstanceOf(Ternary::class.java)
    }

    // Constructs that do not exist

    @Test
    fun `removed and unknown functions are errors`() {
        for (name in listOf("baselineRatio", "operator2g", "operatorHas2G", "loop", "eval", "exec")) {
            val e = error("$name(1)")
            assertThat(e.position).isEqualTo(0)
            assertThat(e.detail).contains("Unknown function")
        }
    }

    @Test
    fun `fields cannot be called and plain names are not allowed`() {
        assertThat(error("event.cell(1)").position).isEqualTo(10)
        assertThat(error("x == 1").detail).contains("Unknown name")
        assertThat(error("event").position).isEqualTo(5)
        assertThat(error("event.").position).isEqualTo(6)
        assertThat(error("event.Cell").position).isEqualTo(6)
        assertThat(error("IdentityRequested").detail).contains("seen or count")
    }

    @Test
    fun `baseline is written with tail or ratio only`() {
        assertThat(error("baseline(m)").position).isEqualTo(11)
        assertThat(error("baseline(m).mean(1)").position).isEqualTo(12)
        assertThat(error("baseline(M).tail(1)").position).isEqualTo(9)
        assertThat(error("baseline(m).tail('x')").position).isEqualTo(17)
    }

    @Test
    fun `function arguments are checked`() {
        assertThat(error("seen(identity_requested)").position).isEqualTo(5)
        assertThat(error("seen(IdentityRequested, 10)").position).isEqualTo(24)
        assertThat(error("count(IdentityRequested)").position).isEqualTo(23)
        assertThat(error("homePlmn(1)").position).isEqualTo(9)
        assertThat(error("homeNetwork(1)").detail).contains("homeNetwork()")
        assertThat(error("recentLongDisconnect(0)").position).isEqualTo(21)
        assertThat(error("recentLongDisconnect(1.5)").position).isEqualTo(21)
        assertThat(error("recentLongDisconnect(525601)").position).isEqualTo(21)
        assertThat(error("selfInducedNetTypeChange(31536001)").position).isEqualTo(25)
        assertThat(GuardExpr.parse("recentLongDisconnect(525600)").nodeCount).isEqualTo(2)
    }

    @Test
    fun `assignment, arithmetic and single operators are errors with their position`() {
        assertThat(error("event.a = 1").position).isEqualTo(8)
        assertThat(error("event.a & 1").detail).contains("&&")
        assertThat(error("event.a | 1").detail).contains("||")
        assertThat(error("event.a + 1").detail).contains("Arithmetic")
        assertThat(error("1 - 1").position).isEqualTo(2)
        assertThat(error("event.a;").position).isEqualTo(7)
    }

    @Test
    fun `chained comparisons are errors`() {
        val e = error("1 < event.a < 3")
        assertThat(e.position).isEqualTo(12)
        assertThat(e.detail).contains("chained")
    }

    // Malformed input

    @Test
    fun `empty and blank text are errors`() {
        assertThat(error("").position).isEqualTo(0)
        assertThat(error("   \n").detail).contains("empty")
    }

    @Test
    fun `incomplete expressions name the end position`() {
        assertThat(error("roaming() &&").position).isEqualTo(12)
        assertThat(error("(roaming()").position).isEqualTo(10)
        assertThat(error("roaming() ? 1").position).isEqualTo(13)
        assertThat(error("seen(").position).isEqualTo(5)
    }

    @Test
    fun `extra tokens after a full expression are errors`() {
        assertThat(error("roaming() homeNetwork()").position).isEqualTo(10)
        assertThat(error("roaming())").position).isEqualTo(9)
        assertThat(error("1 2").position).isEqualTo(2)
    }

    @Test
    fun `bad quoted text is an error`() {
        assertThat(error("'abc").position).isEqualTo(0)
        assertThat(error("'a\nb'").position).isEqualTo(0)
        assertThat(error("'a\\'b'").position).isEqualTo(2)
    }

    @Test
    fun `bad numbers and durations are errors`() {
        assertThat(error("10x").detail).contains("Unknown duration unit")
        assertThat(error("1.5m").detail).contains("whole number")
        assertThat(error("0s").detail).contains("more than zero")
        assertThat(error("366d").detail).contains("longer")
        assertThat(error("99999999999999999999999999ms").detail).contains("longer")
        assertThat(error("10m5").position).isEqualTo(3)
        assertThat(error("1_000").position).isEqualTo(1)
        assertThat(error("9".repeat(400)).detail).contains("too large")
        assertThat(GuardExpr.parse("365d").root).isEqualTo(DurationLiteral(365.days, "365d", 0))
    }

    @Test
    fun `characters outside printable ASCII are errors outside quotes`() {
        val e = error("roaming()  && homeNetwork()")
        assertThat(e.position).isEqualTo(10)
        assertThat(e.detail).contains("U+00A0")
        assertThat(error("event.a == \u0000").detail).contains("U+0000")
        assertThat(root("'café'")).isEqualTo(StringLiteral("café", 0))
    }

    @Test
    fun `the exception message starts with the position`() {
        val e = error("event.a = 1")
        assertThat(e.message).isEqualTo("Position 8: ${e.detail}")
    }

    // Limits

    @Test
    fun `an expression with 64 nodes parses and one with 65 fails`() {
        // A balanced tree keeps the depth low: 32 leaves and 31 operators give 63 nodes, depth 6.
        val leaves32 = balanced(32)
        val tree = GuardExpr.parse(leaves32)
        assertThat(tree.nodeCount).isEqualTo(63)
        assertThat(tree.depth).isEqualTo(6)
        val sixtyFour = GuardExpr.parse("!$leaves32")
        assertThat(sixtyFour.nodeCount).isEqualTo(64)
        val e = error("$leaves32 || true")
        assertThat(e.detail).contains("more than 64 nodes")
    }

    @Test
    fun `an expression of depth 16 parses and one of depth 17 fails`() {
        val depth16 = "!".repeat(15) + "true"
        assertThat(GuardExpr.parse(depth16).depth).isEqualTo(16)
        val e = error("!".repeat(16) + "true")
        assertThat(e.detail).contains("deeper than 16")
        assertThat(e.position).isEqualTo(16)
    }

    @Test
    fun `a left chain deeper than 16 fails although it has few nodes`() {
        val chain = List(17) { "true" }.joinToString(" && ")
        val e = error(chain)
        assertThat(e.detail).contains("deeper than 16")
    }

    @Test
    fun `deep redundant parentheses fail without a stack overflow`() {
        val e = error("(".repeat(500) + "true" + ")".repeat(500))
        assertThat(e.detail).contains("nested too deeply")
        assertThat(error("!".repeat(1000)).detail).contains("nested too deeply")
    }

    @Test
    fun `text longer than 1024 characters fails before parsing`() {
        val ok = "'" + "a".repeat(1022) + "'"
        assertThat(GuardExpr.parse(ok).source.length).isEqualTo(1024)
        val e = error("'" + "a".repeat(1023) + "'")
        assertThat(e.position).isEqualTo(GuardExpr.MAX_LENGTH)
        assertThat(e.detail).contains("1024")
    }

    @Test
    fun `parsed expressions with the same text are equal`() {
        assertThat(GuardExpr.parse("roaming()")).isEqualTo(GuardExpr.parse("roaming()"))
        assertThat(GuardExpr.parse("roaming()").hashCode()).isEqualTo(GuardExpr.parse("roaming()").hashCode())
    }
}
