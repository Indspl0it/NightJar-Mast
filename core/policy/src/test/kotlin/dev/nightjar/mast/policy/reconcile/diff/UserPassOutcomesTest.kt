package dev.nightjar.mast.policy.reconcile.diff

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test

class UserPassOutcomesTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private fun report(
        sim: SimSlot = sim0,
        userChange: Boolean = true,
        executed: Map<String, ExecutionResult> = emptyMap(),
        skipped: Map<String, SkipReason> = emptyMap(),
        fresh: Map<String, RefusalCause> = emptyMap(),
    ) = RunReport(sim, emptyList(), executed, skipped, emptyList(), userChange = userChange, freshRefusals = fresh)

    @Test
    fun `nothing is reported before a pass`() {
        assertThat(UserPassOutcomes().outcome.value).isNull()
    }

    @Test
    fun `a pass that applied or found the values in place is applied`() {
        val outcomes = UserPassOutcomes()

        outcomes.record(report(executed = mapOf("a" to ExecutionResult.Committed, "b" to ExecutionResult.NoChange)))

        assertThat(outcomes.outcome.value).isEqualTo(PassOutcome.APPLIED)
    }

    @Test
    fun `a failed write is failed even when other writes worked`() {
        val outcomes = UserPassOutcomes()

        outcomes.record(
            report(executed = mapOf("a" to ExecutionResult.Committed, "b" to ExecutionResult.Failed("write"))),
        )

        assertThat(outcomes.outcome.value).isEqualTo(PassOutcome.FAILED)
    }

    @Test
    fun `a refusal and an aborted or reverted write are failed`() {
        assertThat(
            UserPassOutcomes.classify(
                report(skipped = mapOf("a" to SkipReason.PREFLIGHT), fresh = mapOf("a" to RefusalCause.NOT_READY)),
            ),
        ).isEqualTo(PassOutcome.FAILED)
        assertThat(UserPassOutcomes.classify(report(executed = mapOf("a" to ExecutionResult.Aborted("x")))))
            .isEqualTo(PassOutcome.FAILED)
        assertThat(UserPassOutcomes.classify(report(executed = mapOf("a" to ExecutionResult.Reverted("x")))))
            .isEqualTo(PassOutcome.FAILED)
    }

    @Test
    fun `a feature the phone does not have or a hold is not a failure of the change`() {
        val skipped = mapOf(
            "a" to SkipReason.UNAVAILABLE,
            "b" to SkipReason.NOT_ENCODED,
            "c" to SkipReason.DRIFT_HOLD,
            "d" to SkipReason.NO_DESIRED,
        )

        assertThat(UserPassOutcomes.classify(report(skipped = skipped))).isEqualTo(PassOutcome.APPLIED)
    }

    @Test
    fun `a stored refusal from an earlier pass is not a failure of this change`() {
        val stored = report(skipped = mapOf("a" to SkipReason.REFUSED, "b" to SkipReason.PREFLIGHT))

        assertThat(UserPassOutcomes.classify(stored)).isEqualTo(PassOutcome.APPLIED)
    }

    @Test
    fun `a feature the phone cannot do is unsupported and never failed`() {
        for (cause in listOf(
            RefusalCause.CAPABILITY_MISSING,
            RefusalCause.UNSUPPORTED,
            RefusalCause.HOOK_NOT_LINKED,
            RefusalCause.NOT_PERMITTED,
        )) {
            val fresh = report(skipped = mapOf("a" to SkipReason.PREFLIGHT), fresh = mapOf("a" to cause))
            assertThat(UserPassOutcomes.classify(fresh)).isEqualTo(PassOutcome.APPLIED)
            val aborted = report(executed = mapOf("a" to ExecutionResult.Aborted("x", cause)))
            assertThat(UserPassOutcomes.classify(aborted)).isEqualTo(PassOutcome.APPLIED)
        }
    }

    @Test
    fun `a change that a call holds is waiting for the call`() {
        val held = ExecutionResult.NotStarted(CallContext.NO_CHANGE_DURING_CALL)

        assertThat(UserPassOutcomes.classify(report(executed = mapOf("a" to held)))).isEqualTo(PassOutcome.WAITING_FOR_CALL)
    }

    @Test
    fun `a write that did not start for another reason is failed`() {
        val other = ExecutionResult.NotStarted("error")

        assertThat(UserPassOutcomes.classify(report(executed = mapOf("a" to other)))).isEqualTo(PassOutcome.FAILED)
    }

    @Test
    fun `a pass without a change of the user is not recorded`() {
        val outcomes = UserPassOutcomes()

        outcomes.record(report(userChange = false, executed = mapOf("a" to ExecutionResult.Failed("write"))))

        assertThat(outcomes.outcome.value).isNull()
    }

    @Test
    fun `the end of the call shows the real result without a mark of the user`() {
        val outcomes = UserPassOutcomes()
        outcomes.record(report(executed = mapOf("a" to ExecutionResult.NotStarted(CallContext.NO_CHANGE_DURING_CALL))))
        assertThat(outcomes.outcome.value).isEqualTo(PassOutcome.WAITING_FOR_CALL)

        // The pass after the call carries no mark of the user. The waiting SIM still takes it.
        outcomes.record(report(userChange = false, executed = mapOf("a" to ExecutionResult.Committed)))

        assertThat(outcomes.outcome.value).isEqualTo(PassOutcome.APPLIED)
    }

    @Test
    fun `the worst SIM wins and a new change clears the outcome`() {
        val outcomes = UserPassOutcomes()
        outcomes.record(report(sim = sim0, executed = mapOf("a" to ExecutionResult.Committed)))
        outcomes.record(report(sim = sim1, executed = mapOf("a" to ExecutionResult.Failed("write"))))
        assertThat(outcomes.outcome.value).isEqualTo(PassOutcome.FAILED)

        outcomes.begin()

        assertThat(outcomes.outcome.value).isNull()
        outcomes.record(report(sim = sim0, executed = mapOf("a" to ExecutionResult.Committed)))
        assertThat(outcomes.outcome.value).isEqualTo(PassOutcome.APPLIED)
    }
}
