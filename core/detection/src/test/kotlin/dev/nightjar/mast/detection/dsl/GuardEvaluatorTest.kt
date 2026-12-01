package dev.nightjar.mast.detection.dsl

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.EmitSeverity
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.dsl.GuardFixtures.FROZEN_CLOCK
import dev.nightjar.mast.detection.dsl.GuardFixtures.IDENTITY
import dev.nightjar.mast.detection.dsl.GuardFixtures.SCHEMA
import dev.nightjar.mast.detection.dsl.GuardFixtures.guard
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class GuardEvaluatorTest {

    private val counters = GuardCounters()
    private val evaluator = GuardEvaluator(counters, nanoTime = FROZEN_CLOCK)

    private fun resultOf(text: String, context: GuardContext, eventTypes: Set<String> = IDENTITY): Boolean? =
        evaluator.evaluate(guard(text, eventTypes), context).value

    private fun imsiRequest(security: String = "SECURITY_STATE_NONE") = FakeGuardContext(
        event = mapOf(
            listOf("identity_type") to GuardValue.Constant("IMSI"),
            listOf("security_state") to GuardValue.ofProtoEnum(security, "SECURITY_STATE_"),
        ),
    )

    // Literals, fields and operators

    @Test
    fun `the sample identity guard is true for an IMSI request before security outside the attach window`() {
        val context = imsiRequest().apply { attachWindow = false }
        val result = evaluator.evaluate(
            guard("event.identity_type == IMSI && event.security_state == NONE && !attachWindow()"),
            context,
        )
        assertThat(result).isEqualTo(GuardResult(value = true, stop = null, steps = result.steps))
        assertThat(result.passed).isTrue()
    }

    @Test
    fun `the sample identity guard is false after security and false in the attach window`() {
        assertThat(resultOf("event.security_state == NONE", imsiRequest("SECURITY_STATE_NAS_SECURE"))).isFalse()
        assertThat(resultOf("!attachWindow()", FakeGuardContext(attachWindow = true))).isFalse()
    }

    @Test
    fun `comparisons of numbers, texts, booleans, durations and constants`() {
        val context = FakeGuardContext(
            event = mapOf(
                listOf("age") to GuardValue.Span(45.seconds),
                listOf("net_type") to GuardValue.Constant("NR_SA"),
            ),
            ctx = mapOf(
                listOf("cell", "pci") to GuardValue.Num(7.0),
                listOf("cell", "plmn") to GuardValue.Text("001-01"),
                listOf("attached") to GuardValue.of(true),
            ),
        )
        assertThat(resultOf("ctx.cell.pci == 7", context)).isTrue()
        assertThat(resultOf("ctx.cell.pci != 7", context)).isFalse()
        assertThat(resultOf("ctx.cell.pci < 7", context)).isFalse()
        assertThat(resultOf("ctx.cell.pci <= 7", context)).isTrue()
        assertThat(resultOf("ctx.cell.pci > 6.5", context)).isTrue()
        assertThat(resultOf("ctx.cell.pci >= 8", context)).isFalse()
        assertThat(resultOf("ctx.cell.pci > -1", context)).isTrue()
        assertThat(resultOf("ctx.cell.plmn == '001-01'", context)).isTrue()
        assertThat(resultOf("ctx.cell.plmn != \"001-01\"", context)).isFalse()
        assertThat(resultOf("ctx.attached == true", context)).isTrue()
        val registration = setOf("RegistrationState")
        assertThat(resultOf("event.age > 30s", context, registration)).isTrue()
        assertThat(resultOf("event.age <= 1m", context, registration)).isTrue()
        assertThat(resultOf("event.age == 45000ms", context, registration)).isTrue()
        assertThat(resultOf("event.net_type == NR_SA", context, registration)).isTrue()
        assertThat(resultOf("event.net_type != NR_SA", context, registration)).isFalse()
    }

    @Test
    fun `the ternary picks one branch`() {
        val on = FakeGuardContext(
            ctx = mapOf(listOf("attached") to GuardValue.of(true), listOf("cell", "pci") to GuardValue.Num(1.0)),
        )
        assertThat(resultOf("ctx.attached ? ctx.cell.pci == 1 : false", on)).isTrue()
        val off = FakeGuardContext(ctx = mapOf(listOf("attached") to GuardValue.of(false)))
        assertThat(resultOf("ctx.attached ? false : true", off)).isTrue()
        assertThat(off.calls).containsExactly("ctx.attached")
    }

    @Test
    fun `and and or stop early and do not call the context for the other side`() {
        val context = FakeGuardContext(roaming = false, homeNetwork = true)
        assertThat(resultOf("roaming() && homeNetwork()", context)).isFalse()
        assertThat(context.calls).containsExactly("roaming()")

        context.calls.clear()
        assertThat(resultOf("homeNetwork() || roaming()", context)).isTrue()
        assertThat(context.calls).containsExactly("homeNetwork()")
    }

    @Test
    fun `negative zero equals zero`() {
        val context = FakeGuardContext(ctx = mapOf(listOf("cell", "pci") to GuardValue.Num(-0.0)))
        assertThat(resultOf("ctx.cell.pci == 0", context)).isTrue()
        assertThat(resultOf("ctx.cell.pci >= 0 && ctx.cell.pci <= 0", context)).isTrue()
    }

    // Context functions

    @Test
    fun `seen and count read the event history`() {
        val context = FakeGuardContext(
            seen = mapOf("IdentityRequested" to true, "SecurityModeObserved" to false),
            counts = mapOf("IdentityRequested" to 3L),
        )
        assertThat(resultOf("seen(IdentityRequested)", context)).isTrue()
        assertThat(resultOf("seen(SecurityModeObserved, 10m)", context)).isFalse()
        assertThat(resultOf("count(IdentityRequested, 10m) >= 3", context)).isTrue()
        assertThat(resultOf("count(IdentityRequested, 10m) > 3", context)).isFalse()
        assertThat(context.calls).containsAtLeast(
            "seen(IdentityRequested, null)",
            "seen(SecurityModeObserved, ${10.minutes})",
            "count(IdentityRequested, ${10.minutes})",
        )
    }

    @Test
    fun `every context function passes its arguments and returns its answer`() {
        val context = FakeGuardContext(
            homePlmn = true, homeNetwork = true, roaming = false, recentLongDisconnect = true, twoGNormalHere = false,
            familiarArea = true, attachWindow = false,
            securityState = GuardValue.ofProtoEnum("SECURITY_STATE_AS_SECURE", "SECURITY_STATE_"),
            selfInduced = false, tail = 0.001, ratio = 4.0,
            ctx = mapOf(listOf("cell", "pci") to GuardValue.Num(12.0)),
        )
        assertThat(resultOf("homePlmn(event.cell)", context)).isTrue()
        assertThat(resultOf("homeNetwork()", context)).isTrue()
        assertThat(resultOf("roaming()", context)).isFalse()
        assertThat(resultOf("recentLongDisconnect(30)", context)).isTrue()
        assertThat(resultOf("twoGNormalHere()", context)).isFalse()
        assertThat(resultOf("familiarArea()", context)).isTrue()
        assertThat(resultOf("attachWindow()", context)).isFalse()
        assertThat(resultOf("securityState() == AS_SECURE", context)).isTrue()
        assertThat(resultOf("selfInducedNetTypeChange(60)", context)).isFalse()
        assertThat(resultOf("baseline(identity_requests).tail(4) < 0.01", context)).isTrue()
        assertThat(resultOf("baseline(paging_rate).ratio(ctx.cell.pci) > 3", context)).isTrue()
        assertThat(context.calls).containsAtLeast(
            "homePlmn(event.cell)", "recentLongDisconnect(30)", "selfInducedNetTypeChange(60)",
            "tail(identity_requests, 4.0)", "ratio(paging_rate, 12.0)",
        )
    }

    // Unknown context

    @Test
    fun `an unknown field makes a comparison unknown and the guard does not pass`() {
        val result = evaluator.evaluate(guard("event.identity_type == IMSI"), GuardContext.NOTHING_KNOWN)
        assertThat(result.value).isNull()
        assertThat(result.passed).isFalse()
        assertThat(result.stop).isNull()
    }

    @Test
    fun `unknown follows three-valued logic`() {
        val context = FakeGuardContext(roaming = null, homeNetwork = true, attachWindow = false)
        assertThat(resultOf("roaming() && attachWindow()", context)).isFalse()
        assertThat(resultOf("roaming() && homeNetwork()", context)).isNull()
        assertThat(resultOf("roaming() || homeNetwork()", context)).isTrue()
        assertThat(resultOf("roaming() || attachWindow()", context)).isNull()
        assertThat(resultOf("!roaming()", context)).isNull()
        assertThat(resultOf("roaming() == true", context)).isNull()
        assertThat(resultOf("roaming() ? true : true", context)).isNull()
    }

    @Test
    fun `an unknown answer never passes either way`() {
        val context = FakeGuardContext(familiarArea = null)
        assertThat(evaluator.evaluate(guard("familiarArea()"), context).passed).isFalse()
        assertThat(evaluator.evaluate(guard("!familiarArea()"), context).passed).isFalse()
        assertThat(evaluator.evaluate(guard("seen(IdentityRequested) && !familiarArea()"), context.apply {
            seen = mapOf("IdentityRequested" to true)
        }).passed).isFalse()
    }

    @Test
    fun `unknown and bad answers of context functions are unknown`() {
        val context = FakeGuardContext(counts = mapOf("IdentityRequested" to -1L), tail = Double.NaN, ratio = null)
        assertThat(resultOf("count(IdentityRequested, 1m) >= 0", context)).isNull()
        assertThat(resultOf("count(SecurityModeObserved, 1m) >= 0", context)).isNull()
        assertThat(resultOf("seen(IdentityRequested)", context)).isNull()
        assertThat(resultOf("baseline(identity_requests).tail(1) < 1", context)).isNull()
        assertThat(resultOf("baseline(paging_rate).ratio(1) > 1", context)).isNull()
        assertThat(resultOf("baseline(paging_rate).ratio(ctx.cell.pci) > 1", context)).isNull()
        assertThat(resultOf("securityState() == NONE", context)).isNull()
        assertThat(resultOf("homePlmn(event.cell)", context)).isNull()
    }

    @Test
    fun `a value of the wrong kind or NaN from the context is unknown`() {
        val context = FakeGuardContext(
            ctx = mapOf(
                listOf("cell", "pci") to GuardValue.Text("seven"),
                listOf("cell", "plmn") to GuardValue.Num(Double.NaN),
                listOf("attached") to GuardValue.Num(1.0),
            ),
            securityState = GuardValue.Text("NONE"),
        )
        assertThat(resultOf("ctx.cell.pci == 7", context)).isNull()
        assertThat(resultOf("ctx.cell.pci > 7", context)).isNull()
        assertThat(resultOf("ctx.attached", context)).isNull()
        assertThat(resultOf("securityState() == NONE", context)).isNull()
        val nan = FakeGuardContext(ctx = mapOf(listOf("cell", "pci") to GuardValue.Num(Double.NaN)))
        assertThat(resultOf("ctx.cell.pci == 1", nan)).isNull()
        assertThat(resultOf("ctx.cell.pci != 1", nan)).isNull()
        assertThat(resultOf("ctx.cell.pci < 1", nan)).isNull()
    }

    @Test
    fun `an infinite baseline ratio still compares`() {
        val context = FakeGuardContext(ratio = Double.POSITIVE_INFINITY)
        assertThat(resultOf("baseline(paging_rate).ratio(2) > 3", context)).isTrue()
    }

    @Test
    fun `a protobuf zero value and an absent enum are unknown`() {
        val unspecified = GuardValue.ofProtoEnum("SECURITY_STATE_UNSPECIFIED", "SECURITY_STATE_")
        assertThat(unspecified).isEqualTo(GuardValue.Unknown)
        assertThat(GuardValue.ofProtoEnum("UNKNOWN", "SECURITY_STATE_")).isEqualTo(GuardValue.Unknown)
        assertThat(GuardValue.ofProtoEnum("  ", "SECURITY_STATE_")).isEqualTo(GuardValue.Unknown)
        assertThat(GuardValue.ofProtoEnum("SECURITY_STATE_NONE", "SECURITY_STATE_"))
            .isEqualTo(GuardValue.Constant("NONE"))
        assertThat(GuardValue.ofProtoEnum("NONE", "SECURITY_STATE_")).isEqualTo(GuardValue.Constant("NONE"))
        assertThat(GuardValue.ofProtoEnum(null, "SECURITY_STATE_")).isEqualTo(GuardValue.Unknown)
        assertThat(GuardValue.ofProtoEnum("", "SECURITY_STATE_")).isEqualTo(GuardValue.Unknown)
        assertThat(GuardValue.ofNumber(Double.NaN)).isEqualTo(GuardValue.Unknown)
        val context = FakeGuardContext(
            securityState = GuardValue.ofProtoEnum("SECURITY_STATE_UNSPECIFIED", "SECURITY_STATE_"),
        )
        // Unspecified never reads as "not NONE": both comparisons are unknown and do not pass.
        assertThat(resultOf("securityState() != NONE", context)).isNull()
        assertThat(resultOf("securityState() == NONE", context)).isNull()
        assertThat(evaluator.evaluate(guard("securityState() != NONE"), context).passed).isFalse()
        val event = FakeGuardContext(
            event = mapOf(listOf("security_state") to unspecified),
        )
        assertThat(resultOf("event.security_state != NONE", event)).isNull()
    }

    @Test
    fun `a raw zero-value or blank constant from the context is unknown`() {
        listOf("UNKNOWN", "UNSPECIFIED", "SECURITY_STATE_UNSPECIFIED", "").forEach { raw ->
            val context = FakeGuardContext(
                event = mapOf(listOf("security_state") to GuardValue.Constant(raw)),
                securityState = GuardValue.Constant(raw),
            )
            assertThat(resultOf("event.security_state != NONE", context)).isNull()
            assertThat(resultOf("securityState() != NONE", context)).isNull()
        }
    }

    // Context failures

    @Test
    fun `a context that throws gives unknown and counts a context error`() {
        val context = FakeGuardContext(roaming = true, failure = IllegalStateException("store closed"))
        val result = evaluator.evaluate(guard("roaming()"), context)
        assertThat(result.value).isNull()
        assertThat(result.stop).isNull()
        assertThat(counters.count(GuardCounters.CONTEXT_ERROR)).isEqualTo(1)
    }

    @Test
    fun `a throwing context still lets a known false side decide`() {
        val throwing = object : GuardContext {
            override fun roaming(): Boolean = throw IllegalStateException("not ready")
            override fun homeNetwork(): Boolean = false
        }
        assertThat(evaluator.evaluate(guard("roaming() && homeNetwork()"), throwing).value).isFalse()
        assertThat(evaluator.evaluate(guard("roaming() || !homeNetwork()"), throwing).value).isTrue()
        assertThat(counters.count(GuardCounters.CONTEXT_ERROR)).isEqualTo(2)
    }

    @Test
    fun `a cancellation from the context passes on`() {
        val context = FakeGuardContext(failure = CancellationException("scope cancelled"))
        assertThrows(CancellationException::class.java) { evaluator.evaluate(guard("roaming()"), context) }
    }

    // Severity

    @Test
    fun `a conditional severity follows its conditions`() {
        val severity = (
            GuardCompiler.severity(
                EmitSeverity.Conditional("count(IdentityRequested, 10m) >= 3 ? HIGH : (roaming() ? INFO : LOW)"),
                SCHEMA,
                IDENTITY,
            ) as GuardCompileResult.Ok
            ).value
        val many = FakeGuardContext(counts = mapOf("IdentityRequested" to 5L))
        assertThat(evaluator.evaluateSeverity(severity, many).severity).isEqualTo(RawSeverity.HIGH)
        val fewAbroad = FakeGuardContext(counts = mapOf("IdentityRequested" to 1L), roaming = true)
        assertThat(evaluator.evaluateSeverity(severity, fewAbroad).severity).isEqualTo(RawSeverity.INFO)
        val fewHome = FakeGuardContext(counts = mapOf("IdentityRequested" to 1L), roaming = false)
        assertThat(evaluator.evaluateSeverity(severity, fewHome).severity).isEqualTo(RawSeverity.LOW)
        val unknown = FakeGuardContext()
        val result = evaluator.evaluateSeverity(severity, unknown)
        assertThat(result.severity).isNull()
        assertThat(result.stop).isNull()
    }

    @Test
    fun `an unknown severity condition can resolve to the lowest leaf`() {
        val compiled = GuardCompiler.severity(
            EmitSeverity.Conditional("roaming() ? HIGH : (homeNetwork() ? LOW : INFO)"),
            SCHEMA,
            IDENTITY,
        )
        val severity = (compiled as GuardCompileResult.Ok).value
        val blank = FakeGuardContext()

        val none = evaluator.evaluateSeverity(severity, blank)
        assertThat(none.severity).isNull()
        assertThat(none.fromUnknown).isTrue()
        assertThat(none.stop).isNull()

        val lowest = evaluator.evaluateSeverity(severity, blank, unknown = UnknownSeverityPolicy.LOWEST_LEAF)
        assertThat(lowest.severity).isEqualTo(RawSeverity.INFO)
        assertThat(lowest.fromUnknown).isTrue()
        assertThat(lowest.stop).isNull()

        // A known condition is not marked as unknown.
        val known = evaluator.evaluateSeverity(
            severity,
            FakeGuardContext(roaming = true),
            unknown = UnknownSeverityPolicy.LOWEST_LEAF,
        )
        assertThat(known).isEqualTo(SeverityResult(RawSeverity.HIGH, null, known.steps, fromUnknown = false))
    }

    @Test
    fun `the lowest leaf is LOW when the expression cannot give INFO`() {
        val compiled = GuardCompiler.severity(EmitSeverity.Conditional("roaming() ? HIGH : LOW"), SCHEMA, IDENTITY)
        val severity = (compiled as GuardCompileResult.Ok).value
        val result = evaluator.evaluateSeverity(
            severity,
            FakeGuardContext(),
            unknown = UnknownSeverityPolicy.LOWEST_LEAF,
        )
        assertThat(result.severity).isEqualTo(RawSeverity.LOW)
    }

    @Test
    fun `a stopped severity has no severity even with the lowest-leaf policy`() {
        val compiled = GuardCompiler.severity(EmitSeverity.Conditional("roaming() ? HIGH : INFO"), SCHEMA, IDENTITY)
        val severity = (compiled as GuardCompileResult.Ok).value
        val result = GuardEvaluator(counters, stepLimit = 1, nanoTime = FROZEN_CLOCK)
            .evaluateSeverity(severity, FakeGuardContext(), unknown = UnknownSeverityPolicy.LOWEST_LEAF)
        assertThat(result.severity).isNull()
        assertThat(result.stop).isEqualTo(GuardStop.STEP_LIMIT)
        assertThat(result.fromUnknown).isFalse()
    }

    @Test
    fun `a fixed severity needs no steps`() {
        val result = evaluator.evaluateSeverity(CompiledSeverity.Fixed(RawSeverity.HIGH), GuardContext.NOTHING_KNOWN)
        assertThat(result).isEqualTo(SeverityResult(RawSeverity.HIGH, null, 0))
    }

    // Purity

    @Test
    fun `the same guard and context give the same result every time`() {
        val g = guard("event.identity_type == IMSI && (count(IdentityRequested, 10m) >= 3 || !homeNetwork())")
        val results = (1..5).map {
            val context = imsiRequest().apply {
                counts = mapOf("IdentityRequested" to 2L)
                homeNetwork = false
            }
            evaluator.evaluate(g, context)
        }
        assertThat(results.toSet()).hasSize(1)
        assertThat(results.first().value).isTrue()
    }
}
