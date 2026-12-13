package dev.nightjar.mast.enforcement.runtime

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.EnforcementEvent.Phase
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EnforcementRuntimeTest {

    // The protocol in order

    @Test
    fun `a change runs observe, plan, preflight, the last read, apply and verify in order`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice())

        val outcome = rig.runtime.execute(action.request())

        assertThat(action.calls).containsExactly("observe", "plan", "preflight", "observe", "apply", "verify").inOrder()
        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(action.device.value).isEqualTo(Values.NEW)
        val record = rig.only()
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
        assertThat(record.readback).isEqualTo(Values.NEW)
        assertThat(rig.phases()).containsExactly(
            Phase.PHASE_BEGIN,
            Phase.PHASE_APPLIED,
            Phase.PHASE_VERIFIED,
            Phase.PHASE_COMMITTED,
        ).inOrder()
    }

    @Test
    fun `the begin record with every field is persisted before apply runs`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice())
        var seenAtApply: List<JournalState> = emptyList()
        action.onApply = { _, txn ->
            val record = rig.journal.get(txn)
            assertThat(record).isNotNull()
            assertThat(record!!.featureId).isEqualTo("block_2g")
            assertThat(record.actionId).isEqualTo("block_2g_action")
            assertThat(record.mechanism).isEqualTo(FakeAction.MECHANISM)
            assertThat(record.target).isEqualTo("block_2g/sim1")
            assertThat(record.sim).isEqualTo(SimSlot(1))
            assertThat(record.prevValue).isEqualTo(Values.PREV)
            assertThat(record.newValue).isEqualTo(Values.NEW)
            assertThat(record.trigger).isEqualTo("reaction")
            assertThat(record.begunMs).isEqualTo(rig.clock.wallMs())
            seenAtApply = rig.journal.persisted.map { it.state }
        }

        rig.runtime.execute(action.request(sim = 1, trigger = "reaction"))

        assertThat(seenAtApply).containsExactly(JournalState.BEGUN)
    }

    @Test
    fun `a setting that already has the value makes no record`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.NEW))

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isEqualTo(TransactionOutcome.NoChange)
        assertThat(rig.journal.persisted).isEmpty()
        assertThat(action.calls).doesNotContain("apply")
    }

    @Test
    fun `a value that cannot be read still applies and reports that the old value is not saved`() = runTest {
        val rig = Rig()
        val device = FakeDevice().apply { readable = false }
        val action = FakeAction(device)

        rig.runtime.execute(action.request())

        // The change ran with an unknown previous value. There is no value to put back.
        assertThat(action.calls).contains("apply")
        val record = rig.journal.persisted.first()
        assertThat(record.prevValue).isNull()
        assertThat(record.prevAbsent).isFalse()
        assertThat(rig.unsaved.events.replayCache).containsExactly(action.featureId)
    }

    @Test
    fun `a value that cannot be read uses the mechanism the action declares and never plans`() = runTest {
        val rig = Rig()
        val device = FakeDevice().apply { readable = false }
        val action = FakeAction(device, mechanism = "radio_power_cycle")

        rig.runtime.execute(action.request())

        assertThat(action.calls).doesNotContain("plan")
        assertThat(rig.journal.persisted.first().mechanism).isEqualTo("radio_power_cycle")
    }

    @Test
    fun `an observe that throws applies with an unknown old value and other targets keep running`() = runTest {
        val rig = Rig()
        val broken = FakeAction(FakeDevice(), featureId = "block_3g", id = "block_3g_action")
        broken.observeThrows = true
        val good = FakeAction(FakeDevice())

        val first = rig.runtime.execute(broken.request())
        val second = rig.runtime.execute(good.request())

        assertThat(first).isInstanceOf(TransactionOutcome.Committed::class.java)
        val record = rig.journal.persisted.first { it.featureId == "block_3g" }
        assertThat(record.prevValue).isNull()
        assertThat(record.prevAbsent).isFalse()
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.unsaved.events.replayCache).containsExactly("block_3g")
        assertThat(second).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(rig.log.messages).isNotEmpty()
    }

    @Test
    fun `a request for another feature or without a trigger starts nothing`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice())
        val other = FakeAction(FakeDevice(), featureId = "block_3g")

        assertThat(rig.runtime.execute(EnforcementRequest(action, other.desired(), "policy")))
            .isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(rig.runtime.execute(action.request(trigger = " ")))
            .isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(rig.journal.persisted).isEmpty()
    }

    @Test
    fun `a journal that cannot persist the begin record starts nothing`() = runTest {
        val rig = Rig()
        rig.journal.crashOnNextWrite()
        val action = FakeAction(FakeDevice())

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(action.calls).doesNotContain("apply")
        assertThat(action.device.value).isEqualTo(Values.PREV)
    }

    // Preflight

    @Test
    fun `a bound check that refuses ends with its reason, writes no journal row and apply never runs`() = runTest {
        val backup = FakeCheck("backup_present", PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "No backup."))
        val rig = Rig(checks = setOf(backup))
        val action = FakeAction(FakeDevice())

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat((outcome as TransactionOutcome.Aborted).reason).startsWith("backup_present: not_available")
        assertThat(action.calls).doesNotContain("apply")
        // The change was refused before anything could be written, so no transaction exists.
        assertThat(rig.journal.persisted).isEmpty()
        assertThat(rig.phases()).isEmpty()
    }

    @Test
    fun `each kind of refusal ends before the journal and before apply`() = runTest {
        val cases = listOf(
            FakeCheck("allow_list", PreflightResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "Not listed.")) to
                "allow_list: not_allow_listed",
            FakeCheck("support", PreflightResult.Unsupported) to "support: unsupported",
            FakeCheck("rate_limit", PreflightResult.Refused(RefuseReason.RATE_LIMITED, "Wait.")) to
                "rate_limit: rate_limited",
            FakeCheck("safe_mode", PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "Safe mode holds.")) to
                "safe_mode: not_available",
            FakeCheck("broken", onCheck = { error("check crashed") }) to "broken: error",
        )
        for ((check, reason) in cases) {
            val rig = Rig(checks = setOf(check))
            val action = FakeAction(FakeDevice())

            val outcome = rig.runtime.execute(action.request())

            assertThat(action.calls).doesNotContain("apply")
            assertThat((outcome as TransactionOutcome.Aborted).reason).startsWith(reason)
            assertThat(rig.journal.persisted).isEmpty()
        }
    }

    @Test
    fun `a check that does not answer in time refuses and writes no journal row`() = runTest {
        val slow = FakeCheck("slow", onCheck = { awaitCancellation() })
        val rig = Rig(checks = setOf(slow))
        val action = FakeAction(FakeDevice())

        val outcome = rig.runtime.execute(action.request())

        assertThat((outcome as TransactionOutcome.Aborted).reason).startsWith("slow: error")
        assertThat(rig.journal.persisted).isEmpty()
        assertThat(action.calls).doesNotContain("apply")
    }

    @Test
    fun `the action's own preflight refusal writes no journal row`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice()).apply {
            preflightResult = PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "No backup.")
        }

        val outcome = rig.runtime.execute(action.request())

        assertThat((outcome as TransactionOutcome.Aborted).reason).startsWith("action_preflight: not_available")
        assertThat(rig.journal.persisted).isEmpty()
        assertThat(action.calls).doesNotContain("apply")
    }

    @Test
    fun `every bound check sees the plan, the transaction and the trigger`() = runTest {
        val check = FakeCheck("backup_present")
        val rig = Rig(checks = setOf(check))
        val action = FakeAction(FakeDevice(), signallingCost = true)

        rig.runtime.execute(action.request(trigger = "user"))

        val context = check.seen.single()
        assertThat(context.txn).isEqualTo(rig.only().txnId)
        assertThat(context.trigger).isEqualTo("user")
        assertThat(context.plan.newValue).isEqualTo(Values.NEW)
        assertThat(context.action.signallingCost).isTrue()
    }

    @Test
    fun `a value that changed before apply aborts the expected-previous check`() = runTest {
        val device = FakeDevice()
        val moves = FakeCheck("mover", onCheck = { device.set(Values.OTHER) })
        val rig = Rig(checks = setOf(moves))
        val action = FakeAction(device)

        rig.runtime.execute(action.request())

        assertThat(rig.only().abortReason).startsWith("expected_previous")
        assertThat(action.calls).doesNotContain("apply")
        assertThat(device.value).isEqualTo(Values.OTHER)
    }

    // Read-back

    @Test
    fun `a read-back mismatch ends failed with expected and actual, sends a notice and writes nothing back`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice()).apply { applyMode = ApplyMode.WRITE_OTHER }
        val notice = async(start = CoroutineStart.UNDISPATCHED) { rig.runtime.notices.first() }

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        // The runtime reports the failure. It never writes the old value back.
        assertThat(action.device.value).isEqualTo(Values.OTHER)
        assertThat(action.reverted).isEmpty()
        val record = rig.only()
        assertThat(record.state).isEqualTo(JournalState.FAILED)
        assertThat(record.abortReason).isEqualTo("readback_mismatch: actual=ff")
        assertThat(record.newValue).isEqualTo(Values.NEW)
        assertThat(rig.phases()).contains(Phase.PHASE_FAILED)
        val sent = notice.await()
        assertThat(sent.expected).isEqualTo(Values.NEW)
        assertThat(sent.actual).isEqualTo(Values.OTHER)
    }

    @Test
    fun `a mismatch is reported the same way when the action could not revert`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice()).apply {
            applyMode = ApplyMode.WRITE_OTHER
            revertMode = RevertMode.THROW
        }

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        assertThat(action.reverted).isEmpty()
        assertThat(rig.only().state).isEqualTo(JournalState.FAILED)
    }

    @Test
    fun `an action that calls a wrong value verified is still a mismatch`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice()).apply {
            applyMode = ApplyMode.WRITE_OTHER
            verifyOverride = { plan -> VerifyResult.Verified(device.state(plan.target)) }
        }

        rig.runtime.execute(action.request())

        assertThat(rig.only().state).isEqualTo(JournalState.FAILED)
        assertThat(action.device.value).isEqualTo(Values.OTHER)
    }

    @Test
    fun `a read-back that is not known and a value that cannot be read leave the record open`() = runTest {
        val rig = Rig()
        val device = FakeDevice()
        val action = FakeAction(device).apply {
            verifyOverride = { _ ->
                device.readable = false
                VerifyResult.Unknown("no read")
            }
        }

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isInstanceOf(TransactionOutcome.Unresolved::class.java)
        assertThat(rig.only().state).isEqualTo(JournalState.BEGUN)
    }

    // Apply results

    @Test
    fun `apply results are settled from the observed value`() = runTest {
        val expected = mapOf(
            ApplyMode.UNCERTAIN_WRITTEN to JournalState.COMMITTED,
            ApplyMode.UNCERTAIN_NOT_WRITTEN to JournalState.ABORTED,
            ApplyMode.THROW_AFTER_WRITE to JournalState.COMMITTED,
            ApplyMode.THROW_BEFORE_WRITE to JournalState.ABORTED,
            ApplyMode.REFUSE to JournalState.ABORTED,
            ApplyMode.FAIL to JournalState.ABORTED,
            ApplyMode.HANG to JournalState.ABORTED,
        )
        for ((mode, state) in expected) {
            val rig = Rig()
            val action = FakeAction(FakeDevice()).apply { applyMode = mode }

            rig.runtime.execute(action.request())

            val record = rig.only()
            assertThat(record.state).isEqualTo(state)
            val wanted = if (state == JournalState.COMMITTED) Values.NEW else Values.PREV
            assertThat(action.device.value).isEqualTo(wanted)
        }
    }

    @Test
    fun `a commit that cannot be persisted keeps the change open, also a risky one, and writes nothing back`() = runTest {
        val plain = Rig()
        val plainAction = FakeAction(FakeDevice())
        // The begin record is written before apply, so the next write is the commit.
        plainAction.onApply = { _, _ -> plain.journal.crashOnNextWrite() }
        val plainOutcome = plain.runtime.execute(plainAction.request())
        assertThat(plainOutcome).isInstanceOf(TransactionOutcome.Unresolved::class.java)
        assertThat(plain.only().state).isEqualTo(JournalState.BEGUN)
        assertThat(plainAction.device.value).isEqualTo(Values.NEW)

        val risky = Rig()
        val riskyAction = FakeAction(FakeDevice(), risky = true)
        riskyAction.onApply = { _, _ -> risky.journal.crashOnNextWrite() }
        val riskyOutcome = risky.runtime.execute(riskyAction.request())
        assertThat(riskyOutcome).isInstanceOf(TransactionOutcome.Unresolved::class.java)
        assertThat(riskyAction.device.value).isEqualTo(Values.NEW)
        assertThat(risky.only().state).isEqualTo(JournalState.BEGUN)
    }

    // Radio changes are heard by every SIM

    @Test
    fun `a radio change of one SIM is also published for the whole device`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(), mechanism = "radio_power_cycle")

        rig.runtime.execute(action.request(sim = 1))

        val steps = rig.bus.publishedEvents.filter { it.enforcement_event != null }
        val own = steps.filter { it.sim == 1 }
        val device = steps.filter { it.sim == -1 }
        assertThat(own.map { it.enforcement_event?.phase }).isNotEmpty()
        assertThat(device.map { it.enforcement_event?.phase }).containsExactlyElementsIn(own.map { it.enforcement_event?.phase }).inOrder()
        assertThat(device.map { it.enforcement_event?.target }).containsExactlyElementsIn(own.map { it.enforcement_event?.target }).inOrder()
        assertThat(steps.map { it.seq }.toSet()).hasSize(steps.size)
    }

    @Test
    fun `a change that does not touch the radio is published for its own SIM only`() = runTest {
        val rig = Rig()

        rig.runtime.execute(FakeAction(FakeDevice(), mechanism = "app_setting").request(sim = 1))

        assertThat(rig.bus.publishedEvents.filter { it.enforcement_event != null }.map { it.sim }.toSet()).containsExactly(1)
    }

    @Test
    fun `a device-wide radio change is not published twice`() = runTest {
        val rig = Rig()

        rig.runtime.execute(FakeAction(FakeDevice(), mechanism = "radio_power_cycle").request(sim = -1))

        val steps = rig.bus.publishedEvents.filter { it.enforcement_event != null }
        assertThat(steps.map { it.sim }.toSet()).containsExactly(-1)
        assertThat(steps.map { it.enforcement_event?.phase }).containsNoDuplicates()
    }

    // Cancellation and IDs

    @Test
    fun `cancelling the caller after the begin record does not leave a half transaction`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice()).apply { applyMode = ApplyMode.SLOW_WRITE }

        val job = launch { rig.runtime.execute(action.request()) }
        advanceTimeBy(FakeAction.SLOW_MS / 2)
        job.cancel()
        advanceUntilIdle()

        assertThat(rig.only().state).isEqualTo(JournalState.COMMITTED)
        assertThat(action.device.value).isEqualTo(Values.NEW)
    }

    @Test
    fun `a transaction ID that the journal already holds starts nothing and writes nothing`() = runTest {
        val rig = Rig()
        // The first change seeds the ID source from this journal. The taken ID is written after
        // the seed, as another writer of the journal would do.
        val seeding = FakeAction(FakeDevice(), featureId = "block_4g", id = "block_4g_action")
        assertThat(rig.runtime.execute(seeding.request())).isInstanceOf(TransactionOutcome.Committed::class.java)
        // The runtime takes its IDs from the process source: the ID after the last one it gave
        // out is the next one the runtime asks for.
        val taken = TxnId(TxnIdSource.PROCESS.next(rig.clock.wallMs()).value + 1)
        val other = FakeAction(FakeDevice(), featureId = "block_3g", id = "block_3g_action")
        assertThat(rig.journal.begin(beginRecord(taken, other))).isTrue()

        val action = FakeAction(FakeDevice())
        val outcome = rig.runtime.execute(action.request())

        // The runtime does not pick another ID and try again. The change is reported as not started.
        assertThat(outcome).isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(action.calls).doesNotContain("apply")
        assertThat(action.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `transaction IDs never repeat and never go back`() {
        val ids = TxnIdSource()
        val first = ids.next(1_000L)
        val second = ids.next(1_000L)
        val third = ids.next(500L)

        assertThat(first.value).isEqualTo(1_000_000L)
        assertThat(second.value).isEqualTo(1_000_001L)
        assertThat(third.value).isEqualTo(1_000_002L)
        assertThat(ids.next(0L).value).isGreaterThan(0L)
    }

    @Test
    fun `a long refusal reason is cut to a bounded length`() = runTest {
        val long = FakeCheck("long", PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "x".repeat(5_000)))
        val rig = Rig(checks = setOf(long))

        val outcome = rig.runtime.execute(FakeAction(FakeDevice()).request())

        assertThat((outcome as TransactionOutcome.Aborted).reason.length).isAtMost(240)
    }

    // A device-wide action: the second SIM starts from the value that the first one left

    private class WideAction(val inner: FakeAction) :
        dev.nightjar.mast.core.api.action.ActionPlugin by inner,
        DeviceWideAction

    @Test
    fun `the two SIM targets of a device-wide action run one after the other and write once`() = runTest {
        val rig = Rig()
        val device = FakeDevice()
        val inner = FakeAction(device).apply { applyMode = ApplyMode.SLOW_WRITE }
        val action = WideAction(inner)

        val first = async { rig.runtime.execute(EnforcementRequest(action, inner.desired(sim = 0), "policy")) }
        val second = async { rig.runtime.execute(EnforcementRequest(action, inner.desired(sim = 1), "policy")) }
        advanceUntilIdle()

        val outcomes = listOf(first.await(), second.await())
        assertThat(outcomes.filterIsInstance<TransactionOutcome.Committed>()).hasSize(1)
        assertThat(outcomes.filterIsInstance<TransactionOutcome.NoChange>()).hasSize(1)
        assertThat(device.value).isEqualTo(Values.NEW)
        assertThat(rig.journal.persisted.map { it.state }).containsExactly(JournalState.COMMITTED)
    }

    // A refusal writes nothing to the phone, so it writes nothing to the journal

    @Test
    fun `a refusal that repeats on every attempt never writes a journal row`() = runTest {
        val limit = FakeCheck("rate_limit", PreflightResult.Refused(RefuseReason.RATE_LIMITED, "rate_limited retry_at=100 reason=backoff"))
        val rig = Rig(checks = setOf(limit))
        val action = FakeAction(FakeDevice())

        val outcomes = (0 until 20).map { rig.runtime.execute(action.request()) }

        assertThat(outcomes.all { it is TransactionOutcome.Aborted }).isTrue()
        assertThat(rig.journal.persisted).isEmpty()
        assertThat(action.calls).doesNotContain("apply")
    }

    @Test
    fun `a refusal that ends lets the change run and only that change is journalled`() = runTest {
        val limit = FakeCheck("rate_limit", PreflightResult.Refused(RefuseReason.RATE_LIMITED, "Wait."))
        val rig = Rig(checks = setOf(limit))
        val action = FakeAction(FakeDevice())
        repeat(3) { rig.runtime.execute(action.request()) }
        assertThat(rig.journal.persisted).isEmpty()

        limit.result = PreflightResult.Ready
        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(rig.journal.persisted.map { it.state }).containsExactly(JournalState.COMMITTED)
    }

    @Test
    fun `an apply that is refused after the begin record still leaves its one aborted record`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice()).apply { applyMode = ApplyMode.REFUSE }

        rig.runtime.execute(action.request())

        // The write was attempted, so the journal keeps the transaction.
        assertThat(rig.only().state).isEqualTo(JournalState.ABORTED)
        assertThat(rig.only().abortReason).startsWith("apply_refused")
    }

    @Test
    fun `a value that moved before apply is journalled because the transaction had begun`() = runTest {
        val device = FakeDevice()
        val rig = Rig(checks = setOf(FakeCheck("mover", onCheck = { device.set(Values.OTHER) })))
        val action = FakeAction(device)

        rig.runtime.execute(action.request())

        assertThat(rig.only().abortReason).startsWith("expected_previous")
    }

    // The typed cause: callers decide from it and never from the text

    private class HookAction(val inner: FakeAction) :
        dev.nightjar.mast.core.api.action.ActionPlugin by inner,
        HookDependentAction

    private suspend fun causeOf(check: FakeCheck, action: dev.nightjar.mast.core.api.action.ActionPlugin? = null): RefusalCause {
        val rig = Rig(checks = setOf(check))
        val used = action ?: FakeAction(FakeDevice())
        val inner = (used as? HookAction)?.inner ?: used as FakeAction
        val request = EnforcementRequest(used, inner.desired(), "policy")
        return (rig.runtime.execute(request) as TransactionOutcome.Aborted).cause
    }

    @Test
    fun `a refusal carries a typed cause from its reason`() = runTest {
        fun refuse(reason: RefuseReason) = FakeCheck("c", PreflightResult.Refused(reason, "Text that can change."))

        assertThat(causeOf(refuse(RefuseReason.RATE_LIMITED))).isEqualTo(RefusalCause.LOOP_GUARD)
        assertThat(causeOf(refuse(RefuseReason.NOT_ALLOW_LISTED))).isEqualTo(RefusalCause.NOT_PERMITTED)
        // A bound check that every change passes says "not ready", never "capability missing".
        assertThat(causeOf(refuse(RefuseReason.NOT_AVAILABLE))).isEqualTo(RefusalCause.NOT_READY)
        assertThat(causeOf(FakeCheck("c", PreflightResult.Unsupported))).isEqualTo(RefusalCause.UNSUPPORTED)
        assertThat(causeOf(FakeCheck("c", onCheck = { error("crashed") }))).isEqualTo(RefusalCause.CHECK_ERROR)
    }

    private suspend fun causeOfOwnPreflight(hook: Boolean): RefusalCause {
        val inner = FakeAction(FakeDevice()).apply {
            preflightResult = PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "any words at all")
        }
        val used: dev.nightjar.mast.core.api.action.ActionPlugin = if (hook) HookAction(inner) else inner
        val rig = Rig()
        return (rig.runtime.execute(EnforcementRequest(used, inner.desired(), "policy")) as TransactionOutcome.Aborted).cause
    }

    @Test
    fun `not available from the own preflight is a missing hook only for an action that needs a hook`() = runTest {
        assertThat(causeOfOwnPreflight(hook = true)).isEqualTo(RefusalCause.HOOK_NOT_LINKED)
        assertThat(causeOfOwnPreflight(hook = false)).isEqualTo(RefusalCause.CAPABILITY_MISSING)
    }

    @Test
    fun `not available from a bound check is never a missing hook, also for an action that needs a hook`() = runTest {
        val check = FakeCheck("journal", PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the journal is not resolved yet"))

        val cause = causeOf(check, HookAction(FakeAction(FakeDevice())))

        assertThat(cause).isEqualTo(RefusalCause.NOT_READY)
        assertThat(cause.standing).isFalse()
    }

    @Test
    fun `a value that moved before apply has the cause value moved`() = runTest {
        val device = FakeDevice()
        val rig = Rig(checks = setOf(FakeCheck("mover", onCheck = { device.set(Values.OTHER) })))

        val outcome = rig.runtime.execute(FakeAction(device).request())

        assertThat((outcome as TransactionOutcome.Aborted).cause).isEqualTo(RefusalCause.VALUE_MOVED)
    }

    @Test
    fun `a value that cannot be read just before apply does not stop the change`() = runTest {
        val device = FakeDevice()
        val rig = Rig(checks = setOf(FakeCheck("blind", onCheck = { device.readable = false })))
        val action = FakeAction(device)

        rig.runtime.execute(action.request())

        assertThat(action.calls).contains("apply")
    }

    @Test
    fun `an apply that fails while the bridge link is down is not ready and is never held as a failed write`() = runTest {
        // The link went down between the checks and the apply, as in a bridge swap at start.
        val link = FakeCheck("bridge_link")
        val rig = Rig(checks = setOf(link))
        val action = FakeAction(FakeDevice()).apply {
            applyMode = ApplyMode.FAIL
            onApply = { _, _ -> link.down = true }
        }

        val outcome = rig.runtime.execute(action.request())

        // Before the fix the cause was a failed write, held until the user acted.
        assertThat((outcome as TransactionOutcome.Aborted).cause).isEqualTo(RefusalCause.NOT_READY)
        assertThat(rig.only().state).isEqualTo(JournalState.ABORTED)
    }

    @Test
    fun `an apply refused while the bridge link is down ends aborted also when the value cannot be read`() = runTest {
        val link = FakeCheck("bridge_link")
        val rig = Rig(checks = setOf(link))
        val device = FakeDevice()
        val action = FakeAction(device).apply {
            applyMode = ApplyMode.REFUSE
            onApply = { _, _ ->
                link.down = true
                device.readable = false
            }
        }

        val outcome = rig.runtime.execute(action.request())

        // Before the fix the record stayed open and the pass reported a failed change.
        assertThat((outcome as TransactionOutcome.Aborted).cause).isEqualTo(RefusalCause.NOT_READY)
        assertThat(rig.only().state).isEqualTo(JournalState.ABORTED)
    }

    @Test
    fun `a failed apply with the bridge link up is still a failed write`() = runTest {
        val rig = Rig(checks = setOf(FakeCheck("bridge_link")))
        val action = FakeAction(FakeDevice()).apply { applyMode = ApplyMode.FAIL }

        val outcome = rig.runtime.execute(action.request())

        assertThat((outcome as TransactionOutcome.Aborted).cause).isEqualTo(RefusalCause.APPLY_FAILED)
    }

    @Test
    fun `a refused apply has the cause of its refuse reason`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice()).apply { applyMode = ApplyMode.REFUSE }

        val outcome = rig.runtime.execute(action.request())

        // The fake refuses with PREV_MISMATCH.
        assertThat((outcome as TransactionOutcome.Aborted).cause).isEqualTo(RefusalCause.VALUE_MOVED)
    }

    @Test
    fun `the slot of the cap goes back when the journal cannot begin`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(), signallingCost = true)
        rig.journal.crashOnNextWrite()
        assertThat(rig.runtime.execute(action.request(trigger = "policy")))
            .isInstanceOf(TransactionOutcome.NotStarted::class.java)

        // The backoff after a taken slot would refuse this one. The slot went back, so it runs.
        val outcome = rig.runtime.execute(action.request(trigger = "policy"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
    }

    @Test
    fun `the slot of the cap goes back when the value moved before apply`() = runTest {
        val device = FakeDevice()
        val mover = FakeCheck("mover", onCheck = { device.set(Values.OTHER) })
        val rig = Rig(checks = setOf(mover))
        val action = FakeAction(device, signallingCost = true)
        rig.runtime.execute(action.request(trigger = "policy"))
        device.set(Values.PREV)
        mover.onCheck = {}

        val outcome = rig.runtime.execute(action.request(trigger = "policy"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
    }

    private fun beginRecord(txn: TxnId, action: FakeAction): JournalRecord = JournalRecord(
        txnId = txn,
        featureId = action.featureId,
        actionId = action.meta.id,
        mechanism = FakeAction.MECHANISM,
        target = "block_3g/sim0",
        sim = SimSlot(0),
        prevValue = Values.PREV,
        newValue = Values.NEW,
        state = JournalState.BEGUN,
        trigger = "policy",
        begunMs = 1L,
    )
}
