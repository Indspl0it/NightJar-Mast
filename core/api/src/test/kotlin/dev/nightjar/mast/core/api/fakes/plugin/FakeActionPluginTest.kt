package dev.nightjar.mast.core.api.fakes.plugin

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import dev.nightjar.mast.core.api.action.Target as ActionTarget

@OptIn(ExperimentalCoroutinesApi::class)
class FakeActionPluginTest {

    private val feature = FakeActionPlugin.DEFAULT_FEATURE_ID
    private val target = ActionTarget(feature, SimSlot(0))
    private val txn = TxnId(7)
    private val desired = DesiredState(target, value = "01", source = "level")

    private fun fake(
        value: String? = "00",
        signallingCost: Boolean = false,
    ) = FakeActionPlugin(
        signallingCost = signallingCost,
        initialValues = mapOf(target to value),
    )

    private suspend fun FakeActionPlugin.planChange(): Plan =
        (plan(desired, observe(target)) as PlanOutcome.Change).plan

    private fun record(
        plan: Plan,
        state: JournalState = JournalState.COMMITTED,
        prevValue: String? = plan.previousValue,
        prevAbsent: Boolean = plan.previousAbsent,
        featureId: String = feature,
    ) = JournalRecord(
        txnId = txn,
        featureId = featureId,
        actionId = "fake_action",
        mechanism = plan.mechanism,
        target = "fake_target",
        sim = plan.target.sim,
        prevValue = prevValue,
        prevAbsent = prevAbsent,
        newValue = plan.newValue,
        readback = plan.newValue,
        state = state,
        trigger = "level",
        abortReason = if (state == JournalState.ABORTED) "test" else null,
        begunMs = 0L,
        committedMs = if (state == JournalState.COMMITTED || state == JournalState.REVERTED) 1L else null,
        revertedMs = if (state == JournalState.REVERTED) 2L else null,
    )

    // Steps in order and the normal path.

    @Test
    fun theNormalPathRunsTheStepsInOrderAndChangesTheValue() = runTest {
        val action = fake()

        val actual = action.observe(target)
        val plan = (action.plan(desired, actual) as PlanOutcome.Change).plan
        val preflight = action.preflight(plan)
        val applied = action.apply(plan, txn)
        val verified = action.verify(plan)

        assertThat(actual).isEqualTo(ActualState(target, "00"))
        assertThat(plan.previousValue).isEqualTo("00")
        assertThat(plan.newValue).isEqualTo("01")
        assertThat(plan.mechanism).isEqualTo(FakeActionPlugin.DEFAULT_MECHANISM)
        assertThat(preflight).isEqualTo(PreflightResult.Ready)
        assertThat(applied).isEqualTo(ApplyResult.Applied("01"))
        assertThat(verified).isEqualTo(VerifyResult.Verified(ActualState(target, "01")))
        assertThat(action.steps()).containsExactly(
            ActionStep.OBSERVE, ActionStep.PLAN, ActionStep.PREFLIGHT, ActionStep.APPLY, ActionStep.VERIFY,
        ).inOrder()
        assertThat(action.appliedTxns()).containsExactly(txn)
    }

    @Test
    fun planGivesNoChangeForTheDesiredValueAndUnknownForAnUnreadableValue() = runTest {
        val same = fake(value = "01")
        val unreadable = FakeActionPlugin()

        assertThat(same.plan(desired, same.observe(target))).isEqualTo(PlanOutcome.NoChange)
        assertThat(unreadable.observe(target)).isEqualTo(ActualState.unknown(target))
        assertThat(unreadable.plan(desired, unreadable.observe(target))).isEqualTo(PlanOutcome.Unknown)
    }

    @Test
    fun anAbsentItemIsPlannedAsAbsent() = runTest {
        val action = fake(value = null)

        val plan = action.planChange()
        action.apply(plan, txn)

        assertThat(plan.previousAbsent).isTrue()
        assertThat(plan.previousValue).isNull()
        assertThat(action.valueOf(target)).isEqualTo(ActualState(target, "01"))
    }

    @Test
    fun planRefusesANonCanonicalValue() = runTest {
        val action = fake()

        assertFailsWith<IllegalArgumentException> {
            action.plan(desired.copy(value = "0A"), action.observe(target))
        }
    }

    // Preflight checks.

    @Test
    fun preflightChecksSupportAllowListAndBackup() = runTest {
        val action = fake()
        val plan = action.planChange()

        action.supported = false
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Unsupported)
        action.supported = true

        action.allowList = setOf(ActionTarget(feature, SimSlot(1)))
        assertThat((action.preflight(plan) as PreflightResult.Refused).reason).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        action.allowList = setOf(target)

        action.available = false
        assertThat((action.preflight(plan) as PreflightResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
        action.available = true

        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)
    }

    // Apply: the guarded writer checks.

    @Test
    fun applyRefusesAnInvalidTransactionAndWritesNothing() = runTest {
        val action = fake()
        val plan = action.planChange()

        val result = action.apply(plan, TxnId(0)) as ApplyResult.Refused

        assertThat(result.reason).isEqualTo(RefuseReason.NO_TXN)
        assertThat(action.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun applyAcceptsANegativeTransactionId() = runTest {
        val action = fake()

        assertThat(action.apply(action.planChange(), TxnId(-1))).isEqualTo(ApplyResult.Applied("01"))
    }

    @Test
    fun applyRepeatsTheAllowListBackupAndSupportChecks() = runTest {
        val action = fake()
        val plan = action.planChange()

        action.allowList = emptySet()
        assertThat((action.apply(plan, txn) as ApplyResult.Refused).reason).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        action.allowList = null
        action.available = false
        assertThat((action.apply(plan, txn) as ApplyResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
        action.available = true
        action.supported = false
        assertThat(action.apply(plan, txn)).isEqualTo(ApplyResult.Unsupported)

        assertThat(action.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun applyRefusesAPlanForAnotherFeature() = runTest {
        val action = fake()
        val other = Plan(ActionTarget("other_feature", SimSlot(0)), "00", false, "01", "fake_setting")

        assertThat((action.apply(other, txn) as ApplyResult.Refused).reason).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
    }

    @Test
    fun applyRefusesWhenTheValueChangedAfterThePlan() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.setValue(target, "02")

        val result = action.apply(plan, txn) as ApplyResult.Refused

        assertThat(result.reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(action.valueOf(target).value).isEqualTo("02")
    }

    @Test
    fun applyRefusesWhenTheValueBecameUnknownOrAbsent() = runTest {
        val action = fake()
        val plan = action.planChange()

        action.setUnknown(target)
        assertThat((action.apply(plan, txn) as ApplyResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
        action.setAbsent(target)
        assertThat((action.apply(plan, txn) as ApplyResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    // Apply: injected faults.

    @Test
    fun aFailedOrRefusedOrUnsupportedWriteChangesNothing() = runTest {
        val action = fake()
        val plan = action.planChange()

        action.failNext(ActionStep.APPLY, ActionFault.Fail("radio busy"))
        assertThat(action.apply(plan, txn)).isEqualTo(ApplyResult.Failed("radio busy"))
        action.failNext(ActionStep.APPLY, ActionFault.Refuse(RefuseReason.NEVER_TOUCH, "protected"))
        assertThat(action.apply(plan, txn)).isEqualTo(ApplyResult.Refused(RefuseReason.NEVER_TOUCH, "protected"))
        action.failNext(ActionStep.APPLY, ActionFault.Unsupported)
        assertThat(action.apply(plan, txn)).isEqualTo(ApplyResult.Unsupported)

        assertThat(action.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun aHangingWriteTimesOutAsUncertainAndChangesNothing() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.failNext(ActionStep.APPLY, ActionFault.Hang)

        val result = action.apply(plan, txn)

        assertThat(result).isInstanceOf(ApplyResult.Uncertain::class.java)
        assertThat(currentTime).isEqualTo(action.writeTimeout.inWholeMilliseconds)
        assertThat(action.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun aThrowingWriteIsUncertain() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.failNext(ActionStep.APPLY, ActionFault.Throw(IllegalStateException("socket closed")))

        assertThat(action.apply(plan, txn)).isInstanceOf(ApplyResult.Uncertain::class.java)
        assertThat(action.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun aWriteWithoutAnswerIsUncertainButTheValueChangedSoVerifyAndRevertWork() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.failNext(ActionStep.APPLY, ActionFault.WrittenNoAnswer)

        val result = action.apply(plan, txn)

        assertThat(result).isInstanceOf(ApplyResult.Uncertain::class.java)
        assertThat(action.verify(plan)).isEqualTo(VerifyResult.Verified(ActualState(target, "01")))
        assertThat(action.revert(record(plan, state = JournalState.BEGUN))).isEqualTo(RevertResult.Reverted("00"))
        assertThat(action.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun aDifferentReadBackGivesAVerifyMismatch() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.failNext(ActionStep.APPLY, ActionFault.ReadBackDiffers("ff"))

        val applied = action.apply(plan, txn)
        val verified = action.verify(plan)

        assertThat(applied).isEqualTo(ApplyResult.Applied("ff"))
        assertThat(verified).isEqualTo(VerifyResult.Mismatch("01", ActualState(target, "ff")))
    }

    @Test
    fun aCancelledCallerCannotStopTheWriteHalfWay() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.failNext(ActionStep.APPLY, ActionFault.WrittenNoAnswer)

        val job = launch { action.apply(plan, txn) }
        runCurrent()
        job.cancel()
        advanceTimeBy(action.writeTimeout.inWholeMilliseconds + 1)
        runCurrent()

        assertThat(job.isCancelled).isTrue()
        assertThat(action.valueOf(target).value).isEqualTo("01")
    }

    @Test
    fun aQueuedFaultIsUsedOnceAndAPersistentFaultStaysUntilCleared() = runTest {
        val action = fake()
        val plan = action.planChange()

        action.failAlways(ActionStep.PREFLIGHT, ActionFault.Refuse(RefuseReason.RATE_LIMITED))
        action.failNext(ActionStep.PREFLIGHT, ActionFault.Unsupported)

        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Unsupported)
        assertThat((action.preflight(plan) as PreflightResult.Refused).reason).isEqualTo(RefuseReason.RATE_LIMITED)
        assertThat((action.preflight(plan) as PreflightResult.Refused).reason).isEqualTo(RefuseReason.RATE_LIMITED)
        action.clearFaults(ActionStep.PREFLIGHT)
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun readFaultsGiveUnknownResults() = runTest {
        val action = fake()
        val plan = action.planChange()

        action.failNext(ActionStep.OBSERVE, ActionFault.Fail())
        action.failNext(ActionStep.PLAN, ActionFault.Fail())
        action.failNext(ActionStep.PREFLIGHT, ActionFault.Fail("no answer"))
        action.failNext(ActionStep.VERIFY, ActionFault.Fail("no read-back"))

        assertThat(action.observe(target)).isEqualTo(ActualState.unknown(target))
        assertThat(action.plan(desired, ActualState(target, "00"))).isEqualTo(PlanOutcome.Unknown)
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "no answer"))
        assertThat(action.verify(plan)).isEqualTo(VerifyResult.Unknown("no read-back"))
    }

    @Test
    fun throwAndHangFaultsReachTheCallerOfReadSteps() = runTest {
        val action = fake()
        action.failNext(ActionStep.OBSERVE, ActionFault.Throw(IllegalStateException("broken")))

        assertFailsWith<IllegalStateException> { action.observe(target) }

        action.failNext(ActionStep.VERIFY, ActionFault.Hang)
        val plan = action.planChange()
        val job = launch { action.verify(plan) }
        advanceTimeBy(60.seconds.inWholeMilliseconds)
        assertThat(job.isActive).isTrue()
        job.cancel()
    }

    @Test
    fun aFaultThatHasNoMeaningForTheStepIsRefused() {
        val action = fake()

        assertFailsWith<IllegalArgumentException> { action.failNext(ActionStep.OBSERVE, ActionFault.Unsupported) }
        assertFailsWith<IllegalArgumentException> { action.failNext(ActionStep.VERIFY, ActionFault.WrittenNoAnswer) }
        assertFailsWith<IllegalArgumentException> { action.failAlways(ActionStep.PREFLIGHT, ActionFault.ReadBackDiffers("00")) }
        assertFailsWith<IllegalArgumentException> { action.failNext(ActionStep.APPLY, ActionFault.Fail(), times = 0) }
        assertFailsWith<IllegalArgumentException> { ActionFault.ReadBackDiffers("FF") }
    }

    // Revert.

    @Test
    fun revertPutsBackThePreviousValue() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.apply(plan, txn)

        val result = action.revert(record(plan))

        assertThat(result).isEqualTo(RevertResult.Reverted("00"))
        assertThat(action.valueOf(target).value).isEqualTo("00")
        assertThat(action.steps().last()).isEqualTo(ActionStep.REVERT)
    }

    @Test
    fun revertOfAnItemThatDidNotExistRemovesIt() = runTest {
        val action = fake(value = null)
        val plan = action.planChange()
        action.apply(plan, txn)

        val result = action.revert(record(plan))

        assertThat(result).isEqualTo(RevertResult.Reverted(null))
        assertThat(action.valueOf(target)).isEqualTo(ActualState(target, null, absent = true))
    }

    @Test
    fun revertRefusesWhenSomethingElseChangedTheValue() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.apply(plan, txn)
        action.setValue(target, "02")

        val result = action.revert(record(plan)) as RevertResult.Refused

        assertThat(result.reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(action.valueOf(target).value).isEqualTo("02")
    }

    @Test
    fun revertReportsNothingToRevert() = runTest {
        val action = fake()
        val plan = action.planChange()

        assertThat(action.revert(record(plan))).isInstanceOf(RevertResult.NothingToRevert::class.java)
        action.apply(plan, txn)
        assertThat(action.revert(record(plan, state = JournalState.ABORTED)))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(action.revert(record(plan, state = JournalState.REVERTED)))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(action.valueOf(target).value).isEqualTo("01")
    }

    @Test
    fun revertRefusesAnUnknownValueAnUnknownPreviousValueAndAnotherFeature() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.apply(plan, txn)

        assertThat((action.revert(record(plan, prevValue = null, prevAbsent = false)) as RevertResult.Refused).reason)
            .isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat((action.revert(record(plan, featureId = "other_feature")) as RevertResult.Refused).reason)
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        action.setUnknown(target)
        assertThat((action.revert(record(plan)) as RevertResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
    }

    @Test
    fun revertWriteFaultsFollowTheGuardedRules() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.apply(plan, txn)
        val record = record(plan)

        action.failNext(ActionStep.REVERT, ActionFault.Hang)
        assertThat(action.revert(record)).isInstanceOf(RevertResult.Uncertain::class.java)
        action.failNext(ActionStep.REVERT, ActionFault.Fail("busy"))
        assertThat(action.revert(record)).isEqualTo(RevertResult.Failed("busy"))
        assertThat(action.valueOf(target).value).isEqualTo("01")

        action.failNext(ActionStep.REVERT, ActionFault.WrittenNoAnswer)
        assertThat(action.revert(record)).isInstanceOf(RevertResult.Uncertain::class.java)
        assertThat(action.valueOf(target).value).isEqualTo("00")
    }

    @Test
    fun aChangeInsideTheRevertWriteGivesThePrecheckResultOfThatMoment() = runTest {
        // Already the previous value: nothing to revert, and the write changes nothing.
        val previous = revertWithChangeInWindow { it.setValue(target, "00") }
        assertThat(previous.first).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(previous.second).isEqualTo(ActualState(target, "00"))

        // Not known: refused as not available.
        val unknown = revertWithChangeInWindow { it.setUnknown(target) }
        assertThat((unknown.first as RevertResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(unknown.second).isEqualTo(ActualState.unknown(target))

        // Another value: refused as a previous value mismatch, and the other value stays.
        val other = revertWithChangeInWindow { it.setValue(target, "02") }
        assertThat((other.first as RevertResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(other.second).isEqualTo(ActualState(target, "02"))
    }

    /** Applies a change, then reverts it while [change] runs inside the revert write window. */
    private suspend fun revertWithChangeInWindow(change: (FakeActionPlugin) -> Unit): Pair<RevertResult, ActualState> {
        val action = fake()
        val plan = action.planChange()
        action.apply(plan, txn)
        action.onWriteStart = { step -> if (step == ActionStep.REVERT) change(action) }
        val result = action.revert(record(plan))
        return result to action.valueOf(target)
    }

    @Test
    fun aChangeInsideTheApplyWriteIsRefusedAsAPreviousValueMismatch() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.onWriteStart = { step -> if (step == ActionStep.APPLY) action.setValue(target, "02") }

        val result = action.apply(plan, txn) as ApplyResult.Refused

        assertThat(result.reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(action.valueOf(target).value).isEqualTo("02")
    }

    @Test
    fun aRevertFaultIsNotUsedWhenThePrecheckAnswers() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.failNext(ActionStep.REVERT, ActionFault.Fail("busy"))

        assertThat(action.revert(record(plan))).isInstanceOf(RevertResult.NothingToRevert::class.java)
        action.apply(plan, txn)
        assertThat(action.revert(record(plan))).isEqualTo(RevertResult.Failed("busy"))
    }

    // Set-up rules.

    @Test
    fun invalidSetUpIsRefused() {
        assertFailsWith<IllegalArgumentException> { FakeActionPlugin(featureId = " ") }
        assertFailsWith<IllegalArgumentException> { FakeActionPlugin(mechanism = "") }
        assertFailsWith<IllegalArgumentException> { FakeActionPlugin(writeTimeout = 0.seconds) }
        assertFailsWith<IllegalArgumentException> { FakeActionPlugin(initialValues = mapOf(target to "zz")) }
        assertFailsWith<IllegalArgumentException> {
            FakeActionPlugin(initialValues = mapOf(ActionTarget("other_feature", SimSlot(0)) to "00"))
        }
        val action = fake()
        assertFailsWith<IllegalArgumentException> { action.setValue(target, "1") }
        assertFailsWith<IllegalArgumentException> { action.setAbsent(ActionTarget("other_feature", SimSlot.DEVICE)) }
    }

    @Test
    fun everyCallIsRecordedWithItsArguments() = runTest {
        val action = fake()
        val plan = action.planChange()
        action.preflight(plan)
        action.apply(plan, txn)

        val calls = action.callLog.calls
        assertThat(calls.map { it.method }).containsExactly("observe", "plan", "preflight", "apply").inOrder()
        assertThat(calls[0].args).containsExactly(target)
        assertThat(calls[3].args).containsExactly(plan, txn).inOrder()
    }
}
