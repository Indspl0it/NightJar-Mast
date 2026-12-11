package dev.nightjar.mast.enforcement.journal

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.ApplyMode
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.KillSignal
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Start-up resolution over the shared journal fake: each open record ends committed, aborted or
 * failed and reverted, and a record that cannot be settled stays open and is retried.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JournalStartupResolverTest {

    @Test
    fun `open records are committed, aborted or reverted from the value on the device`() = runTest {
        val rig = Rig()
        val atNew = FakeAction(FakeDevice(Values.NEW), featureId = "f_new", id = "a_new")
        val atPrev = FakeAction(FakeDevice(Values.PREV), featureId = "f_prev", id = "a_prev")
        val atOther = FakeAction(FakeDevice(Values.OTHER), featureId = "f_other", id = "a_other")
        rig.journal.begin(openRecord(atNew, txn = 1))
        rig.journal.begin(openRecord(atPrev, txn = 2))
        rig.journal.begin(openRecord(atOther, txn = 3))
        val resolver = resolver(rig, atNew, atPrev, atOther)

        val report = resolver.resolveOnce()

        assertThat(report.committed).isEqualTo(1)
        assertThat(report.aborted).isEqualTo(1)
        assertThat(report.failed).isEqualTo(1)
        assertThat(report.complete).isTrue()
        assertThat(rig.journal.get(TxnId(1))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(TxnId(2))?.state).isEqualTo(JournalState.ABORTED)
        val failed = rig.journal.get(TxnId(3))
        assertThat(failed?.state).isEqualTo(JournalState.FAILED)
        assertThat(failed?.abortReason).startsWith(EnforcementRuntime.INTERRUPTED)
        // The interrupted change is reported. Nothing is written back.
        assertThat(atOther.device.value).isEqualTo(Values.OTHER)
        assertThat(rig.journal.unresolved()).isEmpty()
        assertThat(resolver.firstPassDone.value).isTrue()
    }

    @Test
    fun `a record whose value cannot be read stays open`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.OTHER)).apply { device.readable = false }
        rig.journal.begin(openRecord(action, txn = 7))

        val report = resolver(rig, action).resolveOnce()

        assertThat(report.complete).isFalse()
        assertThat(report.open.single().txn).isEqualTo(TxnId(7))
        assertThat(rig.journal.get(TxnId(7))?.state).isEqualTo(JournalState.BEGUN)
        assertThat(action.calls).doesNotContain("revert")
    }

    @Test
    fun `a record without a bound action stays open and nothing is written`() = runTest {
        val rig = Rig()
        val unbound = FakeAction(FakeDevice(Values.OTHER), id = "gone_action")
        rig.journal.begin(openRecord(unbound, txn = 8))
        val log = FakeLog()

        val report = resolver(rig, log = log).resolveOnce()

        assertThat(report.open.single().reason).isEqualTo(JournalStartupResolver.NO_ACTION)
        assertThat(rig.journal.get(TxnId(8))?.state).isEqualTo(JournalState.BEGUN)
        assertThat(unbound.calls).isEmpty()
        assertThat(log.messages.single()).contains("no bound action")
    }

    @Test
    fun `an action with the same id but another feature is not used`() = runTest {
        val rig = Rig()
        val recorded = FakeAction(FakeDevice(Values.OTHER), featureId = "block_2g", id = "shared_id")
        val bound = FakeAction(FakeDevice(Values.OTHER), featureId = "block_3g", id = "shared_id")
        rig.journal.begin(openRecord(recorded, txn = 9))

        val report = resolver(rig, bound).resolveOnce()

        assertThat(report.open.single().reason).isEqualTo(JournalStartupResolver.NO_ACTION)
        assertThat(bound.calls).isEmpty()
    }

    @Test
    fun `a journal that cannot be read resolves nothing and keeps changes locked`() = runTest {
        val rig = Rig()
        val journal = FlakyJournal(rig.journal).apply { failReads = true }
        val resolver = JournalStartupResolver(journal, rig.runtime, emptySet(), FakeLog(), TEST_CONFIG)

        val report = resolver.resolveOnce()

        assertThat(report.readFailed).isTrue()
        assertThat(report.complete).isFalse()
        assertThat(resolver.firstPassDone.value).isFalse()
    }

    @Test
    fun `start waits for a retry call until the value can be read`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.NEW)).apply { device.readable = false }
        rig.journal.begin(openRecord(action, txn = 11))
        val resolver = resolver(rig, action)

        resolver.start(backgroundScope)
        runCurrent()
        // No timer makes a new pass.
        advanceTimeBy(3_600_000)
        runCurrent()
        assertThat(resolver.state.value).isInstanceOf(ResolutionState.Waiting::class.java)

        action.device.readable = true
        resolver.retry()
        runCurrent()

        val done = resolver.state.value as ResolutionState.Done
        assertThat(done.last.complete).isTrue()
        assertThat(done.last.committed).isEqualTo(1)
        assertThat(rig.journal.get(TxnId(11))?.state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun `start makes a new pass when a retry trigger emits after a failed journal read`() = runTest {
        val rig = Rig()
        val journal = FlakyJournal(rig.journal).apply { failReads = true }
        val triggers = MutableSharedFlow<Unit>()
        val resolver = JournalStartupResolver(
            journal, rig.runtime, emptySet(), FakeLog(), TEST_CONFIG,
            retryTriggers = triggers,
        )

        resolver.start(backgroundScope)
        runCurrent()
        journal.failReads = false
        triggers.emit(Unit)
        runCurrent()

        assertThat(journal.reads).isEqualTo(2)
        assertThat((resolver.state.value as ResolutionState.Done).last.complete).isTrue()
        assertThat(resolver.firstPassDone.value).isTrue()
    }

    @Test
    fun `start waits and reports the open record while the value cannot be read`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.OTHER)).apply { device.readable = false }
        rig.journal.begin(openRecord(action, txn = 12))
        val resolver = resolver(rig, action)

        val job = resolver.start(backgroundScope)
        runCurrent()

        val waiting = resolver.state.value as ResolutionState.Waiting
        assertThat(waiting.last.open.map { it.txn }).containsExactly(TxnId(12))
        job.cancel()
        assertThat(rig.journal.get(TxnId(12))?.state).isEqualTo(JournalState.BEGUN)
    }

    @Test
    fun `a second start returns the same job`() = runTest {
        val resolver = resolver(Rig())

        val first = resolver.start(backgroundScope)
        val second = resolver.start(backgroundScope)
        runCurrent()

        assertThat(second).isSameInstanceAs(first)
    }

    @Test
    fun `records over the page limit are settled in the same pass`() = runTest {
        val rig = Rig()
        val actions = (0 until 3).map { FakeAction(FakeDevice(Values.NEW), featureId = "f$it", id = "a$it") }
        actions.forEachIndexed { index, action -> rig.journal.begin(openRecord(action, txn = 20L + index)) }
        val resolver = JournalStartupResolver(
            rig.journal,
            rig.runtime,
            actions.toSet(),
            FakeLog(),
            ResolverConfig(maxPerPass = 2),
        )

        val report = resolver.resolveOnce()

        assertThat(report.committed).isEqualTo(3)
        assertThat(report.skipped).isEqualTo(0)
        assertThat(report.complete).isTrue()
    }

    @Test
    fun `a record that stays open does not stop the pages behind it`() = runTest {
        val rig = Rig()
        val stuck = FakeAction(FakeDevice(Values.NEW), featureId = "f0", id = "a0").apply { device.readable = false }
        val ready = (1 until 4).map { FakeAction(FakeDevice(Values.NEW), featureId = "f$it", id = "a$it") }
        val actions = listOf(stuck) + ready
        actions.forEachIndexed { index, action -> rig.journal.begin(openRecord(action, txn = 30L + index)) }
        val resolver = JournalStartupResolver(
            rig.journal,
            rig.runtime,
            actions.toSet(),
            FakeLog(),
            ResolverConfig(maxPerPass = 2),
        )

        val report = resolver.resolveOnce()

        assertThat(report.committed).isEqualTo(3)
        assertThat(report.open.map { it.txn }).containsExactly(TxnId(30))
    }

    @Test
    fun `a retry after a complete pass settles a record that was opened later`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.NEW))
        val resolver = resolver(rig, action)
        resolver.start(backgroundScope)
        runCurrent()
        assertThat(resolver.state.value).isInstanceOf(ResolutionState.Done::class.java)

        action.device.readable = false
        rig.journal.begin(openRecord(action, txn = 40))
        resolver.retry()
        runCurrent()
        assertThat(resolver.state.value).isInstanceOf(ResolutionState.Waiting::class.java)

        action.device.readable = true
        resolver.retry()
        runCurrent()

        assertThat((resolver.state.value as ResolutionState.Done).last.committed).isEqualTo(1)
        assertThat(rig.journal.get(TxnId(40))?.state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun `a kill inside apply followed by a restart ends with no open record`() = runTest {
        for (mode in listOf(ApplyMode.KILL_BEFORE_WRITE, ApplyMode.KILL_AFTER_WRITE)) {
            val rig = Rig()
            val action = FakeAction(FakeDevice(Values.PREV)).apply { applyMode = mode }
            try {
                rig.runtime.execute(action.request())
            } catch (expected: KillSignal) {
                // The process "dies" here.
            }

            rig.journal.simulateRestart()
            val report = resolver(rig, action, runtime = rig.newRuntime()).resolveOnce()

            assertWithMessage("kill $mode").that(report.complete).isTrue()
            assertWithMessage("kill $mode").that(rig.journal.unresolved()).isEmpty()
            val record = rig.journal.persisted.single()
            val expected = if (record.state == JournalState.COMMITTED) Values.NEW else Values.PREV
            assertWithMessage("device after kill $mode").that(action.device.value).isEqualTo(expected)
        }
    }

    @Test
    fun `an interrupted change with a third value is reported failed and nothing is written back`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.OTHER))
        rig.journal.begin(openRecord(action, txn = 30))

        val report = resolver(rig, action).resolveOnce()

        assertThat(report.complete).isTrue()
        val record = rig.journal.get(TxnId(30))
        assertThat(record?.state).isEqualTo(JournalState.FAILED)
        assertThat(record?.abortReason).startsWith("interrupted")
        assertThat(action.reverted).isEmpty()
        assertThat(action.device.value).isEqualTo(Values.OTHER)
    }

    @Test
    fun `an open revert record is settled from the value and never reverted itself`() = runTest {
        val rig = Rig()
        // Each action has a committed change PREV to NEW and an open revert of it.
        val back = FakeAction(FakeDevice(Values.PREV), featureId = "f_back", id = "a_back")
        val still = FakeAction(FakeDevice(Values.NEW), featureId = "f_still", id = "a_still")
        val other = FakeAction(FakeDevice(Values.OTHER), featureId = "f_other", id = "a_other")
        val pairs = listOf(back to 10L, still to 20L, other to 30L).map { (action, id) ->
            val change = openRecord(action, txn = id, begunMs = 1_000L)
            rig.journal.begin(change)
            rig.journal.transition(change.txnId, JournalState.COMMITTED, 1_001L, readback = Values.NEW)
            val revert = change.copy(
                txnId = TxnId(id + 1),
                prevValue = Values.NEW,
                newValue = Values.PREV,
                trigger = "suspended",
                revertOf = change.txnId,
                begunMs = 2_000L,
                committedMs = null,
            )
            rig.journal.begin(revert)
            action to change.txnId
        }

        val report = resolver(rig, back, still, other).resolveOnce()

        assertThat(report.complete).isTrue()
        // Back at the previous value: the revert commits and the change is reverted.
        assertThat(rig.journal.get(TxnId(11))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(TxnId(10))?.state).isEqualTo(JournalState.REVERTED)
        // Nothing written: the revert aborts and the change stays committed.
        assertThat(rig.journal.get(TxnId(21))?.state).isEqualTo(JournalState.ABORTED)
        assertThat(rig.journal.get(TxnId(20))?.state).isEqualTo(JournalState.COMMITTED)
        // Any other value: the revert fails and the value stays. The change is never applied again.
        assertThat(rig.journal.get(TxnId(31))?.state).isEqualTo(JournalState.FAILED)
        assertThat(other.device.value).isEqualTo(Values.OTHER)
        pairs.forEach { (action, _) -> assertThat(action.calls).doesNotContain("revert") }
        assertThat(rig.journal.unresolved().filter { it.state == JournalState.BEGUN }).isEmpty()
    }

    @Test
    fun `an open revert of a change that created its value is settled when the value is gone`() = runTest {
        val rig = Rig()
        val created = FakeAction(FakeDevice(absent = true), featureId = "f_created", id = "a_created")
        val change = openRecord(created, txn = 40).copy(prevValue = null, prevAbsent = true)
        rig.journal.begin(change)
        rig.journal.transition(change.txnId, JournalState.COMMITTED, 1_001L, readback = Values.NEW)
        rig.journal.begin(
            change.copy(
                txnId = TxnId(41),
                prevValue = Values.NEW,
                prevAbsent = false,
                newValue = null,
                trigger = "restore_all",
                revertOf = change.txnId,
                begunMs = 2_000L,
                committedMs = null,
            ),
        )

        val report = resolver(rig, created).resolveOnce()

        assertThat(report.complete).isTrue()
        assertThat(rig.journal.get(TxnId(41))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(TxnId(40))?.state).isEqualTo(JournalState.REVERTED)
    }

    @Test
    fun `only the newest committed risky change at its previous value is marked reverted`() = runTest {
        val rig = Rig()
        // A risky change that holds: its value is the new value.
        val holds = FakeAction(FakeDevice(Values.NEW), featureId = "f_holds", id = "a_holds", risky = true)
        committed(rig, holds, txn = 50, risky = true)
        // A plain change at its previous value is drift, which the reconciler reports. It stays.
        val plain = FakeAction(FakeDevice(Values.PREV), featureId = "f_plain", id = "a_plain")
        committed(rig, plain, txn = 51, risky = false)
        // An older risky change under a newer committed change of the same setting stays.
        val stacked = FakeAction(FakeDevice(Values.PREV), featureId = "f_stacked", id = "a_stacked", risky = true)
        committed(rig, stacked, txn = 52, risky = true, begunMs = 1_000L)
        committed(rig, stacked, txn = 53, risky = false, begunMs = 2_000L, prev = Values.NEW, new = Values.PREV)
        // A newer aborted record changed nothing, so the risky change under it is still checked.
        val underAbort = FakeAction(FakeDevice(Values.PREV), featureId = "f_abort", id = "a_abort", risky = true)
        committed(rig, underAbort, txn = 54, risky = true, begunMs = 1_000L)
        val aborted = openRecord(underAbort, txn = 55, begunMs = 2_000L)
        rig.journal.begin(aborted)
        rig.journal.transition(aborted.txnId, JournalState.ABORTED, 2_001L, abortReason = "refused")
        // A risky change whose value is a third value is neither applied nor reverted: it stays.
        val other = FakeAction(FakeDevice(Values.OTHER), featureId = "f_other", id = "a_other", risky = true)
        committed(rig, other, txn = 56, risky = true)

        val report = resolver(rig, holds, plain, stacked, underAbort, other).resolveOnce()

        assertThat(report.reverted).isEqualTo(1)
        assertThat(report.complete).isTrue()
        assertThat(rig.journal.get(TxnId(50))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(TxnId(51))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(TxnId(52))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(TxnId(53))?.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.get(TxnId(54))?.state).isEqualTo(JournalState.REVERTED)
        assertThat(rig.journal.get(TxnId(56))?.state).isEqualTo(JournalState.COMMITTED)
        listOf(holds, plain, stacked, underAbort, other).forEach { action ->
            assertThat(action.calls).containsNoneOf("apply", "revert")
        }
    }

    @Test
    fun `a committed risky change whose value cannot be read stays committed and is retried`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.PREV), risky = true).apply { device.readable = false }
        committed(rig, action, txn = 60, risky = true)
        val resolver = resolver(rig, action)

        val first = resolver.resolveOnce()
        action.device.readable = true
        val second = resolver.resolveOnce()

        assertThat(first.complete).isFalse()
        assertThat(first.open.single().txn).isEqualTo(TxnId(60))
        assertThat(second.complete).isTrue()
        assertThat(second.reverted).isEqualTo(1)
        assertThat(rig.journal.get(TxnId(60))?.state).isEqualTo(JournalState.REVERTED)
    }

    /** Begins and commits a change of [action] from [prev] to [new]. */
    private suspend fun committed(
        rig: Rig,
        action: FakeAction,
        txn: Long,
        risky: Boolean,
        begunMs: Long = 1_000L,
        prev: String = Values.PREV,
        new: String = Values.NEW,
    ) {
        val record = openRecord(action, txn = txn, begunMs = begunMs).copy(prevValue = prev, newValue = new, risky = risky)
        rig.journal.begin(record)
        rig.journal.transition(record.txnId, JournalState.COMMITTED, begunMs + 1, readback = new)
    }

    private fun resolver(
        rig: Rig,
        vararg actions: FakeAction,
        log: FakeLog = FakeLog(),
        runtime: EnforcementRuntime = rig.runtime,
    ): JournalStartupResolver = JournalStartupResolver(rig.journal, runtime, actions.toSet(), log, TEST_CONFIG)
}
