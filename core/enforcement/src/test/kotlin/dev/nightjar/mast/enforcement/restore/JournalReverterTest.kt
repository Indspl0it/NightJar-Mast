package dev.nightjar.mast.enforcement.restore

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TargetLocks
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class JournalReverterTest {
    private val rig = Rig()
    private val log = FakeLog()
    private val reverter = JournalReverter(rig.journal, rig.clock, log)

    /** [inner] with a first read that never returns. */
    private class HangingFirstRead(val inner: FakeAction) : ActionPlugin by inner {
        var reads = 0

        override suspend fun observe(target: Target): ActualState {
            reads += 1
            if (reads == 1) awaitCancellation()
            return inner.observe(target)
        }
    }

    private suspend fun commit(action: ActionPlugin, inner: FakeAction) {
        val outcome = rig.runtime.execute(EnforcementRequest(action, inner.desired(Values.NEW), "policy"))
        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
    }

    @Test
    fun revertPutsBackThePreviousValueAndMarksTheRecordReverted() = runTest {
        val device = FakeDevice()
        val action = FakeAction(device)
        commit(action, action)

        val outcome = reverter.revert(rig.journal.persisted.single(), action, "user")

        assertThat(outcome.succeeded).isTrue()
        assertThat(device.value).isEqualTo(Values.PREV)
        assertThat(rig.journal.persisted.first { it.revertOf == null }.state).isEqualTo(JournalState.REVERTED)
    }

    @Test
    fun aReadThatHangsDoesNotStopTheRevert() = runTest {
        val device = FakeDevice()
        val inner = FakeAction(device)
        commit(inner, inner)
        val hanging = HangingFirstRead(inner)

        val outcome = reverter.revert(rig.journal.persisted.single(), hanging, "user")

        assertThat(outcome.succeeded).isTrue()
        assertThat(device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun aRevertDuringACallIsSkippedAndKeepsTheRecordCommitted() = runTest {
        val device = FakeDevice()
        val action = FakeAction(device)
        commit(action, action)
        val calls = FakeCallContext(CallActivity.CALL)
        val duringCall = JournalReverter(rig.journal, rig.clock, log, calls = calls)
        val record = rig.journal.persisted.single()

        val outcome = duringCall.revert(record, action, "user")

        assertThat(outcome).isEqualTo(RevertOutcome.SkippedForCall)
        assertThat(device.value).isEqualTo(Values.NEW)
        assertThat(rig.journal.persisted.single().state).isEqualTo(JournalState.COMMITTED)

        calls.set(CallActivity.IDLE)
        assertThat(duringCall.revert(record, action, "user").succeeded).isTrue()
        assertThat(device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun aChangeThatIsCommittedWhileTheRevertWaitsForTheLockIsPartOfTheRevert() = runTest {
        val device = FakeDevice()
        val action = FakeAction(device)
        commit(action, action)
        val first = rig.journal.persisted.single()
        val locks = TargetLocks()
        val lockedReverter = JournalReverter(rig.journal, rig.clock, log, targetLocks = locks)
        val release = CompletableDeferred<Unit>()
        val holder = launch { locks.withLock(action, action.target()) { release.await() } }
        runCurrent()

        // The revert has the record of the first change, and waits for the lock of the setting.
        val outcome = async { lockedReverter.revert(first, action, "user") }
        runCurrent()
        // A newer change commits in the meantime (the runtime has its own lock here).
        val newer = rig.runtime.execute(EnforcementRequest(action, action.desired(Values.OTHER), "policy"))
        assertThat(newer).isInstanceOf(TransactionOutcome.Committed::class.java)
        release.complete(Unit)
        holder.join()

        assertThat(outcome.await().succeeded).isTrue()
        // The chain was read after the lock: the newer change is reverted too, and no record stays open.
        assertThat(device.value).isEqualTo(Values.PREV)
        assertThat(rig.journal.persisted.filter { it.revertOf == null }.map { it.state })
            .containsExactly(JournalState.REVERTED, JournalState.REVERTED)
    }
}
