package dev.nightjar.mast.enforcement.journal

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.restore.JournalReverter
import dev.nightjar.mast.enforcement.restore.OpenChain
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.restore.RevertOutcome
import dev.nightjar.mast.enforcement.runtime.ApplyMode
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.RuntimeConfig
import dev.nightjar.mast.enforcement.runtime.TargetLocks
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The start-up resolution settles only crash leftovers: it takes the lock of each setting and
 * reads the record again under it, so a transaction that runs now is never settled in its place.
 * It leaves research writes alone and settles nothing while a call is active.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JournalResolverLockTest {
    private val rig = Rig()
    private val locks = TargetLocks()

    @Test
    fun `a failed change that runs now gets one notice, never a second interrupted one`() = runTest {
        val action = FakeAction(FakeDevice(Values.PREV)).apply { applyMode = ApplyMode.WRITE_OTHER }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        action.onApply = { _, _ ->
            started.complete(Unit)
            release.await()
        }
        val runtime = runtime(CallContext.NONE)
        val resolver = resolver(runtime, action)

        val live = async { runtime.execute(action.request()) }
        started.await()
        // The begin record is open in the journal while apply runs.
        assertThat(rig.journal.unresolved().single().state).isEqualTo(JournalState.BEGUN)
        val pass = async { resolver.resolveOnce() }
        runCurrent()
        // Thread two waits for the lock of the setting that thread one holds.
        assertThat(pass.isCompleted).isFalse()

        release.complete(Unit)
        val outcome = live.await()
        val report = pass.await()

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        assertThat(report.failed).isEqualTo(0)
        assertThat(report.complete).isTrue()
        assertThat(runtime.notices.replayCache).hasSize(1)
        assertThat(rig.journal.persisted.single().abortReason.orEmpty()).doesNotContain(EnforcementRuntime.INTERRUPTED)
    }

    @Test
    fun `a revert that runs now is never marked aborted by the resolution`() = runTest {
        val inner = FakeAction(FakeDevice(Values.PREV))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val action = object : ActionPlugin by inner {
            override suspend fun revert(record: JournalRecord): RevertResult {
                started.complete(Unit)
                release.await()
                return inner.revert(record)
            }
        }
        val runtime = runtime(CallContext.NONE)
        val committed = runtime.execute(inner.request().copy(action = action)) as TransactionOutcome.Committed
        val change = checkNotNull(rig.journal.get(committed.txn))
        val reverter = JournalReverter(rig.journal, rig.clock, rig.log, targetLocks = locks)
        val resolver = resolver(runtime, action, reverter)

        val live = async { reverter.revertChain(OpenChain(listOf(change)), action, "test") }
        started.await()
        val revertRecord = rig.journal.unresolved().single { it.revertOf == change.txnId }
        val pass = async { resolver.resolveOnce() }
        runCurrent()
        assertThat(pass.isCompleted).isFalse()
        assertThat(rig.journal.get(revertRecord.txnId)?.state).isEqualTo(JournalState.BEGUN)

        release.complete(Unit)
        val outcome = live.await()
        val report = pass.await()

        assertThat(outcome).isInstanceOf(RevertOutcome.Reverted::class.java)
        assertThat(report.aborted).isEqualTo(0)
        assertThat(rig.journal.get(revertRecord.txnId)?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(change.txnId)?.state).isEqualTo(JournalState.REVERTED)
        assertThat(inner.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `a crash leftover is still settled under the lock`() = runTest {
        val action = FakeAction(FakeDevice(Values.NEW))
        rig.journal.begin(openRecord(action, txn = 5))

        val report = resolver(runtime(CallContext.NONE), action).resolveOnce()

        assertThat(report.committed).isEqualTo(1)
        assertThat(rig.journal.get(TxnId(5))?.state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun `a research write is never settled and never counted as open`() = runTest {
        val action = FakeAction(FakeDevice(Values.OTHER), featureId = "research", id = "research_raw_write")
        rig.journal.begin(openRecord(action, txn = 9).copy(trigger = RestoreEverything.RESEARCH_TRIGGER))

        val report = resolver(runtime(CallContext.NONE), action).resolveOnce()

        assertThat(report.complete).isTrue()
        assertThat(report.open).isEmpty()
        assertThat(rig.journal.get(TxnId(9))?.state).isEqualTo(JournalState.BEGUN)
        assertThat(action.calls).isEmpty()
    }

    @Test
    fun `nothing is settled during a call and the end of the call settles it`() = runTest {
        val calls = FakeCallContext(CallActivity.CALL)
        val action = FakeAction(FakeDevice(Values.NEW))
        rig.journal.begin(openRecord(action, txn = 12))
        val resolver = resolver(runtime(calls), action, calls = calls)

        resolver.start(backgroundScope)
        runCurrent()

        val waiting = resolver.state.value as ResolutionState.Waiting
        assertThat(waiting.last.open.single().reason).isEqualTo(CallContext.NO_CHANGE_DURING_CALL)
        assertThat(rig.journal.get(TxnId(12))?.state).isEqualTo(JournalState.BEGUN)
        assertThat(action.calls).isEmpty()

        calls.set(CallActivity.IDLE)
        runCurrent()

        assertThat((resolver.state.value as ResolutionState.Done).last.committed).isEqualTo(1)
        assertThat(rig.journal.get(TxnId(12))?.state).isEqualTo(JournalState.COMMITTED)
    }

    private fun runtime(calls: CallContext): EnforcementRuntime =
        EnforcementRuntime(rig.journal, emptySet(), rig.bus, rig.clock, rig.log, RuntimeConfig.DEFAULT, locks, calls = calls)

    private fun resolver(
        runtime: EnforcementRuntime,
        action: ActionPlugin,
        reverter: JournalReverter = JournalReverter(rig.journal, rig.clock, rig.log, targetLocks = locks),
        calls: CallContext = CallContext.NONE,
    ): JournalStartupResolver = JournalStartupResolver(
        journal = rig.journal,
        runtime = runtime,
        actions = setOf(action),
        log = rig.log,
        config = TEST_CONFIG,
        reverter = reverter,
        clock = rig.clock,
        targetLocks = locks,
        calls = calls,
    )
}
