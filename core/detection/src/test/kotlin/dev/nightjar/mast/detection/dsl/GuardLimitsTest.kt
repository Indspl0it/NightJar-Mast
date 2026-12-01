package dev.nightjar.mast.detection.dsl

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.EmitSeverity
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.dsl.GuardFixtures.FROZEN_CLOCK
import dev.nightjar.mast.detection.dsl.GuardFixtures.IDENTITY
import dev.nightjar.mast.detection.dsl.GuardFixtures.SCHEMA
import dev.nightjar.mast.detection.dsl.GuardFixtures.guard
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.time.Duration

class GuardLimitsTest {

    /** A clock that moves [stepNanos] forward at every reading. */
    private class SteppingClock(private val stepNanos: Long, start: Long = 0L) : () -> Long {
        var now = start

        override fun invoke(): Long {
            val value = now
            now += stepNanos
            return value
        }
    }

    private val counters = GuardCounters()

    // Step limit

    @Test
    fun `the default step limit is 1000 and every compiled guard stays far below it`() {
        assertThat(GuardEvaluator.DEFAULT_STEP_LIMIT).isEqualTo(1000)
        // The largest tree the parser accepts has 64 nodes, and each node is one step at most.
        // Eight groups of four terms: 63 nodes and depth 12, inside the parser limits.
        val group = (1..4).joinToString(" && ", prefix = "(", postfix = ")") { "ctx.attached" }
        val big = (1..8).joinToString(" && ") { group }
        val result = GuardEvaluator(counters, nanoTime = FROZEN_CLOCK).evaluate(
            guard(big),
            FakeGuardContext(ctx = mapOf(listOf("attached") to GuardValue.of(true))),
        )
        assertThat(result.value).isTrue()
        assertThat(result.steps).isAtMost(64)
        assertThat(counters.count(GuardCounters.STEP_LIMIT)).isEqualTo(0)
    }

    @Test
    fun `an evaluation over the step limit is false and counts dsl_step_limit`() {
        val evaluator = GuardEvaluator(counters, stepLimit = 3, nanoTime = FROZEN_CLOCK)
        val context = FakeGuardContext(roaming = true, homeNetwork = true, attachWindow = true)
        val result = evaluator.evaluate(guard("roaming() && homeNetwork() && attachWindow()"), context)
        assertThat(result.value).isNull()
        assertThat(result.passed).isFalse()
        assertThat(result.stop).isEqualTo(GuardStop.STEP_LIMIT)
        assertThat(result.steps).isEqualTo(4)
        assertThat(counters.count("dsl_step_limit")).isEqualTo(1)
    }

    @Test
    fun `a guard that fits the step limit exactly finishes`() {
        val evaluator = GuardEvaluator(counters, stepLimit = 3, nanoTime = FROZEN_CLOCK)
        val context = FakeGuardContext(roaming = true, homeNetwork = true)
        val result = evaluator.evaluate(guard("roaming() && homeNetwork()"), context)
        assertThat(result).isEqualTo(GuardResult(true, null, 3))
        assertThat(counters.count(GuardCounters.STEP_LIMIT)).isEqualTo(0)
    }

    @Test
    fun `a severity over the step limit has no severity and counts dsl_step_limit`() {
        val compiled = GuardCompiler.severity(EmitSeverity.Conditional("roaming() ? HIGH : LOW"), SCHEMA, IDENTITY)
        val severity = (compiled as GuardCompileResult.Ok).value
        val result = GuardEvaluator(counters, stepLimit = 2, nanoTime = FROZEN_CLOCK)
            .evaluateSeverity(severity, FakeGuardContext(roaming = true))
        assertThat(result.severity).isNull()
        assertThat(result.stop).isEqualTo(GuardStop.STEP_LIMIT)
        assertThat(counters.count(GuardCounters.STEP_LIMIT)).isEqualTo(1)
    }

    @Test
    fun `a step limit below 1 is a configuration error`() {
        assertThrows(IllegalArgumentException::class.java) { GuardEvaluator(counters, stepLimit = 0) }
    }

    // Time budget

    @Test
    fun `an evaluation over its time budget is false and counts dsl_time_budget`() {
        // Each clock reading moves 1 ms. The budget of 2 ms runs out on the third reading.
        val evaluator = GuardEvaluator(counters, nanoTime = SteppingClock(1_000_000L))
        val context = FakeGuardContext(roaming = true, homeNetwork = true, attachWindow = true)
        val result = evaluator.evaluate(guard("roaming() && homeNetwork() && attachWindow()"), context, budgetMs = 2)
        assertThat(result.value).isNull()
        assertThat(result.stop).isEqualTo(GuardStop.TIME_BUDGET)
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(1)
        assertThat(counters.count(GuardCounters.STEP_LIMIT)).isEqualTo(0)
    }

    @Test
    fun `a slow context call stops the evaluation after the call`() {
        val clock = SteppingClock(0L)
        val slow = object : GuardContext {
            override fun roaming(): Boolean {
                clock.now += 50_000_000L
                return true
            }
        }
        val result = GuardEvaluator(counters, nanoTime = clock).evaluate(guard("roaming()"), slow, budgetMs = 10)
        assertThat(result.stop).isEqualTo(GuardStop.TIME_BUDGET)
        assertThat(result.passed).isFalse()
    }

    @Test
    fun `a one-time slow first evaluation gets one more try and passes`() {
        // The first call of the context costs 50 ms (as class loading does), later calls cost nothing.
        val clock = SteppingClock(0L)
        var calls = 0
        val coldOnce = object : GuardContext {
            override fun roaming(): Boolean {
                calls += 1
                if (calls == 1) clock.now += 50_000_000L
                return true
            }
        }
        val result = GuardEvaluator(counters, nanoTime = clock).evaluate(guard("roaming()"), coldOnce, budgetMs = 2)
        assertThat(result.value).isTrue()
        assertThat(result.stop).isNull()
        assertThat(calls).isEqualTo(2)
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(0)
    }

    @Test
    fun `a guard that is slow every time stops after the second try and counts one stop`() {
        val clock = SteppingClock(0L)
        var calls = 0
        val alwaysSlow = object : GuardContext {
            override fun roaming(): Boolean {
                calls += 1
                clock.now += 50_000_000L
                return true
            }
        }
        val result = GuardEvaluator(counters, nanoTime = clock).evaluate(guard("roaming()"), alwaysSlow, budgetMs = 2)
        assertThat(result.stop).isEqualTo(GuardStop.TIME_BUDGET)
        assertThat(result.passed).isFalse()
        assertThat(calls).isEqualTo(2)
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(1)
    }

    /**
     * A context whose context functions each cost 50 ms on their first call and nothing later, as
     * class loading and the first compile of each code path do in a cold process. All answer true.
     */
    private class ColdProcessContext(private val clock: SteppingClock) : GuardContext {
        val calls = mutableListOf<String>()
        private val warm = mutableSetOf<String>()

        private fun call(name: String): Boolean {
            if (warm.add(name)) clock.now += 50_000_000L
            calls += name
            return true
        }

        override fun roaming(): Boolean = call("roaming")

        override fun homeNetwork(): Boolean = call("homeNetwork")

        override fun familiarArea(): Boolean = call("familiarArea")

        override fun attachWindow(): Boolean = call("attachWindow")

        override fun twoGNormalHere(): Boolean = call("twoGNormalHere")

        override fun seen(eventType: String, window: Duration?): Boolean = call("seen")
    }

    @Test
    fun `the first evaluation of a fresh evaluator in a cold process keeps its result`() {
        // Five cold steps, each far over the 2 ms budget. Every try passes one more of them.
        val clock = SteppingClock(0L)
        val cold = ColdProcessContext(clock)
        val guard = guard("roaming() && homeNetwork() && familiarArea() && attachWindow() && twoGNormalHere()")
        val result = GuardEvaluator(counters, nanoTime = clock).evaluate(guard, cold, budgetMs = 2)
        assertThat(result.value).isTrue()
        assertThat(result.stop).isNull()
        assertThat(cold.calls.count { it == "roaming" }).isEqualTo(GuardEvaluator.MAX_TIME_TRIES)
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(0)
        // The next evaluation is warm and needs one try.
        cold.calls.clear()
        assertThat(GuardEvaluator(counters, nanoTime = clock).evaluate(guard, cold, budgetMs = 2).value).isTrue()
        assertThat(cold.calls).hasSize(5)
    }

    @Test
    fun `the first severity of a fresh evaluator in a cold process keeps its severity`() {
        val clock = SteppingClock(0L)
        val cold = ColdProcessContext(clock)
        val compiled = GuardCompiler.severity(
            EmitSeverity.Conditional("(roaming() && homeNetwork() && familiarArea()) ? HIGH : LOW"),
            SCHEMA,
            IDENTITY,
        )
        val severity = (compiled as GuardCompileResult.Ok).value
        val result = GuardEvaluator(counters, nanoTime = clock).evaluateSeverity(severity, cold, budgetMs = 2)
        assertThat(result.severity).isEqualTo(RawSeverity.HIGH)
        assertThat(result.stop).isNull()
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(0)
    }

    @Test
    fun `a cold start with more cold steps than tries stays unknown and counts one stop`() {
        val clock = SteppingClock(0L)
        val cold = ColdProcessContext(clock)
        val guard = guard(
            "roaming() && homeNetwork() && familiarArea() && attachWindow() && twoGNormalHere()" +
                " && seen(IdentityRequested)",
        )
        val result = GuardEvaluator(counters, nanoTime = clock).evaluate(guard, cold, budgetMs = 2)
        assertThat(result.stop).isEqualTo(GuardStop.TIME_BUDGET)
        assertThat(result.passed).isFalse()
        assertThat(cold.calls.count { it == "roaming" }).isEqualTo(GuardEvaluator.MAX_TIME_TRIES)
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(1)
    }

    @Test
    fun `a predicate over its budget gives unknown even after a cold first try`() {
        // The first call also pays a one-time cost, and every call costs 5 ms, more than the
        // 2 ms budget. The second try stops at the same step, so it is final.
        val clock = SteppingClock(0L)
        var calls = 0
        val slow = object : GuardContext {
            override fun roaming(): Boolean {
                calls += 1
                clock.now += if (calls == 1) 50_000_000L else 5_000_000L
                return true
            }
        }
        val result = GuardEvaluator(counters, nanoTime = clock).evaluate(guard("roaming()"), slow, budgetMs = 2)
        assertThat(result.value).isNull()
        assertThat(result.stop).isEqualTo(GuardStop.TIME_BUDGET)
        assertThat(calls).isEqualTo(2)
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(1)
    }

    @Test
    fun `a predicate whose every step is slow gives unknown after two tries`() {
        // Each clock reading moves 1 ms, so every try runs out of its 3 ms budget right after the
        // first call, at the same step.
        val evaluator = GuardEvaluator(counters, nanoTime = SteppingClock(1_000_000L))
        val context = FakeGuardContext(roaming = true, homeNetwork = true, familiarArea = true)
        val result = evaluator.evaluate(guard("roaming() && homeNetwork() && familiarArea()"), context, budgetMs = 3)
        assertThat(result.value).isNull()
        assertThat(result.stop).isEqualTo(GuardStop.TIME_BUDGET)
        assertThat(context.calls).containsExactly("roaming()", "roaming()")
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(1)
    }

    @Test
    fun `a step limit stop is final and gets no second try`() {
        var calls = 0
        val counting = object : GuardContext {
            override fun roaming(): Boolean {
                calls += 1
                return true
            }

            override fun homeNetwork(): Boolean = true
        }
        val result = GuardEvaluator(counters, stepLimit = 2, nanoTime = FROZEN_CLOCK)
            .evaluate(guard("roaming() && homeNetwork()"), counting)
        assertThat(result.stop).isEqualTo(GuardStop.STEP_LIMIT)
        assertThat(calls).isEqualTo(1)
        assertThat(counters.count(GuardCounters.STEP_LIMIT)).isEqualTo(1)
    }

    @Test
    fun `a one-time slow first severity gets one more try`() {
        val compiled = GuardCompiler.severity(EmitSeverity.Conditional("roaming() ? HIGH : LOW"), SCHEMA, IDENTITY)
        val severity = (compiled as GuardCompileResult.Ok).value
        val clock = SteppingClock(0L)
        var calls = 0
        val coldOnce = object : GuardContext {
            override fun roaming(): Boolean {
                calls += 1
                if (calls == 1) clock.now += 50_000_000L
                return true
            }
        }
        val result = GuardEvaluator(counters, nanoTime = clock).evaluateSeverity(severity, coldOnce, budgetMs = 2)
        assertThat(result.stop).isNull()
        assertThat(result.severity).isNotNull()
        assertThat(calls).isEqualTo(2)
        assertThat(counters.count(GuardCounters.TIME_BUDGET)).isEqualTo(0)
    }

    @Test
    fun `a larger budget lets the same evaluation finish`() {
        val evaluator = GuardEvaluator(counters, nanoTime = SteppingClock(1_000_000L))
        val context = FakeGuardContext(roaming = true, homeNetwork = true, attachWindow = true)
        val result = evaluator.evaluate(guard("roaming() && homeNetwork() && attachWindow()"), context, budgetMs = 50)
        assertThat(result.value).isTrue()
        assertThat(result.stop).isNull()
    }

    @Test
    fun `budgets out of range move into 1 to the descriptor maximum`() {
        val context = FakeGuardContext(roaming = true)
        // 0 and negative budgets act as 1 ms: two 1 ms readings after the start are over it.
        val tight = GuardEvaluator(counters, nanoTime = SteppingClock(1_000_000L))
        assertThat(tight.evaluate(guard("roaming()"), context, budgetMs = 0).stop).isEqualTo(GuardStop.TIME_BUDGET)
        assertThat(tight.evaluate(guard("roaming()"), context, budgetMs = -5).stop).isEqualTo(GuardStop.TIME_BUDGET)
        // A huge budget acts as the maximum, so a 200 ms call is still over it.
        val clock = SteppingClock(0L)
        val slow = object : GuardContext {
            override fun roaming(): Boolean {
                clock.now += (AnalyzerDescriptor.MAX_BUDGET_MS + 1) * 1_000_000L
                return true
            }
        }
        val result = GuardEvaluator(counters, nanoTime = clock)
            .evaluate(guard("roaming()"), slow, budgetMs = Int.MAX_VALUE)
        assertThat(result.stop).isEqualTo(GuardStop.TIME_BUDGET)
    }

    @Test
    fun `the budget works when the monotonic clock wraps`() {
        val evaluator = GuardEvaluator(counters, nanoTime = SteppingClock(1_000L, start = Long.MAX_VALUE - 1_500L))
        val result = evaluator.evaluate(guard("roaming()"), FakeGuardContext(roaming = true), budgetMs = 2)
        assertThat(result.value).isTrue()
        assertThat(result.stop).isNull()
    }

    @Test
    fun `counters are shared and listed by name`() {
        val evaluator = GuardEvaluator(counters, stepLimit = 1, nanoTime = FROZEN_CLOCK)
        repeat(3) { evaluator.evaluate(guard("roaming() && homeNetwork()"), FakeGuardContext(roaming = true)) }
        assertThat(counters.snapshot()).containsExactly(
            GuardCounters.STEP_LIMIT, 3L,
            GuardCounters.TIME_BUDGET, 0L,
            GuardCounters.CONTEXT_ERROR, 0L,
        ).inOrder()
        assertThat(counters.count("no_such_counter")).isEqualTo(0)
    }
}
