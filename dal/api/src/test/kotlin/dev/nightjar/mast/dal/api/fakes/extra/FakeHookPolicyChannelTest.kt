package dev.nightjar.mast.dal.api.fakes.extra

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.READ_BACK_MISMATCH_TEXT
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookDecision
import dev.nightjar.mast.dal.api.provider.extra.HookDecisionRequest
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyRule
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyTable
import dev.nightjar.mast.dal.api.provider.extra.HookState
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.PipelineHealth
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

class FakeHookPolicyChannelTest {
    private val txn = TxnId(1)

    private fun table(version: Long, action: HookAction = HookAction.PROMPT) = HookPolicyTable(
        version = version,
        rules = listOf(HookPolicyRule(HookPolicyKind.ESIM, "download", action)),
        defaultAction = HookAction.ALLOW,
    )

    private fun request(id: Long) = HookDecisionRequest(
        requestId = id,
        kind = HookPolicyKind.ESIM,
        hookId = "esim_confirm",
        summary = "eSIM profile download",
        timeout = 10.seconds,
    )

    private fun ControlResult.reason(): RefuseReason = (this as ControlResult.Refused).reason

    @Test
    fun aPushIsAcknowledgedWithItsVersion() = runTest {
        val hook = FakeHookPolicyChannel()

        val result = hook.pushPolicy(table(3), txn)

        assertThat(result).isInstanceOf(ControlResult.Done::class.java)
        assertThat(HookPolicyTable.decodeAck((result as ControlResult.Done).readBack)).isEqualTo(3L)
        assertThat(hook.activeTable).isEqualTo(table(3))
    }

    @Test
    fun theAckCodecRoundTripsAndRejectsBadLengths() {
        for (v in listOf(0L, 1L, 255L, 256L, Long.MAX_VALUE)) {
            assertThat(HookPolicyTable.decodeAck(HookPolicyTable.encodeAck(v))).isEqualTo(v)
        }
        assertThat(HookPolicyTable.decodeAck(null)).isNull()
        assertThat(HookPolicyTable.decodeAck(ByteArray(7))).isNull()
        assertThat(HookPolicyTable.decodeAck(ByteArray(9))).isNull()
    }

    @Test
    fun anAbsentModuleMakesEveryPushUnsupported() = runTest {
        val hook = FakeHookPolicyChannel(initialState = HookState.ABSENT)

        // Absent comes first, before the txn check.
        assertThat(hook.pushPolicy(table(1), TxnId(0))).isEqualTo(ControlResult.Unsupported)
        assertThat(hook.activeTable).isNull()
    }

    @Test
    fun aLoadingModuleIsNotAvailable() = runTest {
        val hook = FakeHookPolicyChannel(initialState = HookState.LOADING)

        assertThat(hook.pushPolicy(table(1), txn).reason()).isEqualTo(RefuseReason.NOT_AVAILABLE)
    }

    @Test
    fun aDegradedModuleStillAppliesTheTable() = runTest {
        val hook = FakeHookPolicyChannel(initialState = HookState.DEGRADED)

        assertThat(hook.pushPolicy(table(1), txn)).isInstanceOf(ControlResult.Done::class.java)
    }

    @Test
    fun theGuardRefusesABadTxn() = runTest {
        val hook = FakeHookPolicyChannel()
        assertThat(hook.pushPolicy(table(1), TxnId(0)).reason()).isEqualTo(RefuseReason.NO_TXN)
        assertThat(hook.activeTable).isNull()
    }

    @Test
    fun anOlderOrConflictingVersionIsRefused() = runTest {
        val hook = FakeHookPolicyChannel()
        hook.pushPolicy(table(5), txn)

        assertThat(hook.pushPolicy(table(4), txn).reason()).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(hook.pushPolicy(table(5, HookAction.BLOCK), txn).reason()).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(hook.pushPolicy(table(-1), txn).reason()).isEqualTo(RefuseReason.PREV_MISMATCH)
        // The same table again is accepted.
        assertThat(hook.pushPolicy(table(5), txn)).isInstanceOf(ControlResult.Done::class.java)
        assertThat(hook.activeTable).isEqualTo(table(5))
    }

    @Test
    fun aWrongAckFailsAndKeepsTheOldTable() = runTest {
        val hook = FakeHookPolicyChannel()
        hook.pushPolicy(table(1), txn)
        hook.ackOverride = 1L

        assertThat(hook.pushPolicy(table(2), txn)).isInstanceOf(ControlResult.Failed::class.java)
        assertThat(hook.activeTable).isEqualTo(table(1))
    }

    @Test
    fun aReadBackMismatchAppliesTheTableAndFails() = runTest {
        val hook = FakeHookPolicyChannel()
        hook.faults.failNext("pushPolicy", FakeFault.AppliedButReadBackDiffers())

        assertThat(hook.pushPolicy(table(2), txn)).isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(hook.activeTable).isEqualTo(table(2))
    }

    @Test
    fun aFaultLeavesTheTableUnchanged() = runTest {
        val hook = FakeHookPolicyChannel()
        hook.faults.failNext("pushPolicy", FakeFault.Unsupported)

        assertThat(hook.pushPolicy(table(2), txn)).isEqualTo(ControlResult.Unsupported)
        assertThat(hook.activeTable).isNull()
    }

    @Test
    fun requestsAreDeliveredAndAnsweredOnce() = runTest {
        val hook = FakeHookPolicyChannel()
        hook.decisionRequests().test {
            assertThat(hook.emitRequest(request(1))).isTrue()
            assertThat(awaitItem()).isEqualTo(request(1))
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(hook.pendingRequests.keys).containsExactly(1L)

        hook.answer(1L, HookDecision.BLOCK)
        hook.answer(1L, HookDecision.ALLOW)
        hook.answer(99L, HookDecision.ALLOW)

        assertThat(hook.answers).containsExactly(1L, HookDecision.BLOCK)
        assertThat(hook.pendingRequests).isEmpty()
    }

    @Test
    fun aDuplicateRequestIdIsRejectedWhilePending() {
        val hook = FakeHookPolicyChannel()

        assertThat(hook.emitRequest(request(1))).isTrue()
        assertThat(hook.emitRequest(request(1))).isFalse()
    }

    @Test
    fun aTimedOutRequestCannotBeAnswered() = runTest {
        val hook = FakeHookPolicyChannel()
        hook.emitRequest(request(1))

        assertThat(hook.timeOut(1L)).isTrue()
        assertThat(hook.timeOut(1L)).isFalse()
        hook.answer(1L, HookDecision.ALLOW)
        assertThat(hook.answers).isEmpty()
    }

    @Test
    fun pendingRequestsAreBounded() {
        val hook = FakeHookPolicyChannel()
        var accepted = 0
        for (id in 1L..(FakeHookPolicyChannel.MAX_PENDING + 10).toLong()) {
            if (hook.emitRequest(request(id))) accepted++
        }

        assertThat(accepted).isAtMost(FakeHookPolicyChannel.MAX_PENDING)
        assertThat(hook.pendingRequests.size).isEqualTo(accepted)
    }

    @Test
    fun answersAreBounded() = runTest {
        val hook = FakeHookPolicyChannel()
        val total = FakeHookPolicyChannel.MAX_ANSWERS + 5
        for (id in 1L..total.toLong()) {
            hook.emitRequest(request(id))
            hook.answer(id, HookDecision.ALLOW)
        }

        assertThat(hook.answers.size).isEqualTo(FakeHookPolicyChannel.MAX_ANSWERS)
        assertThat(hook.answers.keys.first()).isEqualTo(6L)
        assertThat(hook.answers.keys.last()).isEqualTo(total.toLong())
    }

    @Test
    fun goingAbsentClearsTheTableTheRequestsAndTheStatuses() = runTest {
        val hook = FakeHookPolicyChannel()
        hook.pushPolicy(table(1), txn)
        hook.emitRequest(request(1))
        hook.setHookStatus("stk", PipelineHealth())

        hook.setState(HookState.ABSENT)

        assertThat(hook.state.value).isEqualTo(HookState.ABSENT)
        assertThat(hook.activeTable).isNull()
        assertThat(hook.pendingRequests).isEmpty()
        assertThat(hook.hookStatuses.value).isEmpty()
        assertThat(hook.emitRequest(request(2))).isFalse()
        hook.setHookStatus("stk", PipelineHealth())
        assertThat(hook.hookStatuses.value).isEmpty()
    }

    @Test
    fun hookStatusesAreKeptPerHook() {
        val hook = FakeHookPolicyChannel()
        hook.setHookStatus("stk", PipelineHealth())
        hook.setHookStatus("mmi", PipelineHealth())

        assertThat(hook.hookStatuses.value.keys).containsExactly("stk", "mmi")
        assertFailsWith<IllegalArgumentException> { hook.setHookStatus(" ", PipelineHealth()) }
    }
}
