package dev.nightjar.mast.core.api.fakes.store

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

class FakeJournalStoreTest {

    private fun begun(txn: Long, begunMs: Long = txn * 10, risky: Boolean = false, watchdogUntilMs: Long? = null) =
        JournalRecord(
            txnId = TxnId(txn),
            featureId = "block_2g",
            actionId = "set_pref",
            mechanism = "framework",
            target = "preferred_network",
            prevValue = "01",
            newValue = "02",
            state = JournalState.BEGUN,
            trigger = "preset",
            risky = risky,
            watchdogUntilMs = watchdogUntilMs,
            begunMs = begunMs,
        )

    @Test
    fun beginStoresOnlyNewBegunRecords() = runTest {
        val store = FakeJournalStore()

        assertThat(store.begin(begun(1))).isTrue()
        assertThat(store.begin(begun(1))).isFalse()
        assertThat(store.begin(begun(0))).isFalse()
        assertThat(store.begin(begun(2).copy(state = JournalState.FAILED))).isFalse()
        assertThat(store.get(TxnId(1))?.state).isEqualTo(JournalState.BEGUN)
        assertThat(store.get(TxnId(2))).isNull()
    }

    @Test
    fun aFailedRecordKeepsItsReadBack() = runTest {
        val store = FakeJournalStore()
        store.begin(begun(1))

        assertThat(store.transition(TxnId(1), JournalState.FAILED, 20L, "ff", "bad")).isTrue()

        assertThat(store.get(TxnId(1))?.readback).isEqualTo("ff")
    }

    @Test
    fun aFailedChangeCanBeMarkedRevertedButAnAbortedOneCannot() = runTest {
        val store = FakeJournalStore()
        store.begin(begun(1))
        store.begin(begun(2))
        store.transition(TxnId(1), JournalState.FAILED, 20L, "ff", "bad")
        store.transition(TxnId(2), JournalState.ABORTED, 20L, null, "none")

        assertThat(store.transition(TxnId(1), JournalState.REVERTED, 30L, "01", null)).isTrue()
        assertThat(store.transition(TxnId(1), JournalState.REVERTED, 31L, "01", null)).isFalse()
        assertThat(store.transition(TxnId(2), JournalState.REVERTED, 30L, "01", null)).isFalse()
        assertThat(store.get(TxnId(1))?.state).isEqualTo(JournalState.REVERTED)
    }

    @Test
    fun theStateMachineAllowsOnlyForwardSteps() = runTest {
        val store = FakeJournalStore()
        store.begin(begun(1))

        assertThat(store.transition(TxnId(1), JournalState.REVERTED, 5L, null, null)).isFalse()
        assertThat(store.transition(TxnId(1), JournalState.BEGUN, 5L, null, null)).isFalse()
        assertThat(store.transition(TxnId(1), JournalState.COMMITTED, 20L, "02", null)).isTrue()
        assertThat(store.transition(TxnId(1), JournalState.ABORTED, 21L, null, "late")).isFalse()
        assertThat(store.transition(TxnId(1), JournalState.REVERTED, 30L, "01", null)).isTrue()
        assertThat(store.transition(TxnId(1), JournalState.COMMITTED, 31L, null, null)).isFalse()

        val record = store.get(TxnId(1))
        assertThat(record?.state).isEqualTo(JournalState.REVERTED)
        assertThat(record?.committedMs).isEqualTo(20L)
        assertThat(record?.revertedMs).isEqualTo(30L)
        assertThat(record?.readback).isEqualTo("01")
    }

    @Test
    fun anUnknownTxnCannotMove() = runTest {
        val store = FakeJournalStore()

        assertThat(store.transition(TxnId(9), JournalState.COMMITTED, 1L, null, null)).isFalse()
    }

    @Test
    fun valuesThatTheRecordRefusesAreRejectedWithoutAThrow() = runTest {
        val store = FakeJournalStore()
        store.begin(begun(1))

        // An abort needs a reason, and a read-back must be hex.
        assertThat(store.transition(TxnId(1), JournalState.ABORTED, 5L, null, null)).isFalse()
        assertThat(store.transition(TxnId(1), JournalState.COMMITTED, 5L, "zz", null)).isFalse()
        assertThat(store.get(TxnId(1))?.state).isEqualTo(JournalState.BEGUN)
        assertThat(store.transition(TxnId(1), JournalState.ABORTED, 5L, null, "emergency_started")).isTrue()
    }

    @Test
    fun aCrashedWriteStoresNothingAndARestartKeepsTheDiskCopy() = runTest {
        val store = FakeJournalStore()
        store.begin(begun(1))
        store.crashOnNextWrite()

        assertFailsWith<IOException> { store.transition(TxnId(1), JournalState.COMMITTED, 20L, null, null) }
        assertThat(store.get(TxnId(1))?.state).isEqualTo(JournalState.BEGUN)

        store.simulateRestart()

        assertThat(store.restarts).isEqualTo(1)
        assertThat(store.persisted.map { it.state }).containsExactly(JournalState.BEGUN)
        assertThat(store.unresolved().map { it.txnId }).containsExactly(TxnId(1))
        // The crash flag does not survive the restart.
        assertThat(store.transition(TxnId(1), JournalState.COMMITTED, 20L, null, null)).isTrue()
    }

    @Test
    fun aCrashedBeginLeavesNoRecord() = runTest {
        val store = FakeJournalStore()
        store.crashOnNextWrite()

        assertFailsWith<IOException> { store.begin(begun(1)) }
        assertThat(store.get(TxnId(1))).isNull()
        assertThat(store.persisted).isEmpty()
    }

    @Test
    fun unresolvedHoldsBegunAndRiskyCommitsInsideTheWatchdog() = runTest {
        var now = 100L
        val store = FakeJournalStore(clockMs = { now })
        store.begin(begun(1, begunMs = 30))
        store.begin(begun(2, begunMs = 10, risky = true, watchdogUntilMs = 200))
        store.begin(begun(3, begunMs = 20))
        store.transition(TxnId(2), JournalState.COMMITTED, 15L, null, null)
        store.transition(TxnId(3), JournalState.COMMITTED, 25L, null, null)

        assertThat(store.unresolved().map { it.txnId.value }).containsExactly(2L, 1L).inOrder()

        now = 201L
        assertThat(store.unresolved().map { it.txnId.value }).containsExactly(1L)
    }

    @Test
    fun newestFirstPagesByTxn() = runTest {
        val store = FakeJournalStore()
        for (t in 1L..5L) store.begin(begun(t))

        assertThat(store.newestFirst(2, null).map { it.txnId.value }).containsExactly(5L, 4L).inOrder()
        assertThat(store.newestFirst(2, TxnId(4)).map { it.txnId.value }).containsExactly(3L, 2L).inOrder()
        assertThat(store.newestFirst(10, TxnId(1))).isEmpty()
        assertThat(store.newestFirst(10, TxnId(99))).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.newestFirst(0, null) }
    }

    @Test
    fun observeEmitsTheNewestRecordsUpToTheLimit() = runTest {
        val store = FakeJournalStore()
        store.observe(2).test {
            assertThat(awaitItem()).isEmpty()
            store.begin(begun(1))
            assertThat(awaitItem().map { it.txnId.value }).containsExactly(1L)
            store.begin(begun(2))
            store.begin(begun(3))
            assertThat(expectMostRecentItem().map { it.txnId.value }).containsExactly(3L, 2L).inOrder()
        }
        assertFailsWith<IllegalArgumentException> { store.observe(0) }
    }
}
