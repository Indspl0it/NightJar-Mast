package dev.nightjar.mast.enforcement.journal

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class JournalHistoryTest {
    private val action = FakeAction(FakeDevice())

    @Test
    fun `an applied change shows its values, mechanism, trigger, time and read-back`() {
        val record = openRecord(action, txn = 1, begunMs = 1_000L)
            .copy(state = JournalState.COMMITTED, readback = Values.NEW, committedMs = 1_500L)

        val entry = JournalEntry.of(record)

        assertThat(entry.previousValue).isEqualTo(Values.PREV)
        assertThat(entry.newValue).isEqualTo(Values.NEW)
        assertThat(entry.mechanism).isEqualTo(FakeAction.MECHANISM)
        assertThat(entry.trigger).isEqualTo("policy")
        assertThat(entry.timeMs).isEqualTo(1_500L)
        assertThat(entry.begunMs).isEqualTo(1_000L)
        assertThat(entry.status).isEqualTo(EntryStatus.APPLIED)
        assertThat(entry.readbackResult).isEqualTo(ReadbackResult.MATCHES)
    }

    @Test
    fun `a failed change shows a read-back that differs and its reason`() {
        val record = openRecord(action, txn = 2)
            .copy(state = JournalState.FAILED, abortReason = "readback_mismatch (undone): actual=ff")

        val entry = JournalEntry.of(record)

        assertThat(entry.status).isEqualTo(EntryStatus.FAILED)
        assertThat(entry.readbackResult).isEqualTo(ReadbackResult.DIFFERS)
        assertThat(entry.reason).contains("actual=ff")
        assertThat(entry.timeMs).isEqualTo(record.begunMs)
    }

    @Test
    fun `a stored read-back that is not the new value differs in any state`() {
        val record = openRecord(action, txn = 3)
            .copy(state = JournalState.COMMITTED, readback = Values.OTHER, committedMs = 2_000L)

        assertThat(JournalEntry.of(record).readbackResult).isEqualTo(ReadbackResult.DIFFERS)
    }

    @Test
    fun `open and stopped changes have no read-back`() {
        val open = JournalEntry.of(openRecord(action, txn = 4))
        val stopped = JournalEntry.of(
            openRecord(action, txn = 5).copy(state = JournalState.ABORTED, abortReason = "emergency_veto"),
        )

        assertThat(open.status).isEqualTo(EntryStatus.NOT_FINISHED)
        assertThat(open.readbackResult).isEqualTo(ReadbackResult.NONE)
        assertThat(stopped.status).isEqualTo(EntryStatus.STOPPED)
        assertThat(stopped.readbackResult).isEqualTo(ReadbackResult.NONE)
    }

    @Test
    fun `a restored change uses the revert time`() {
        val record = openRecord(action, txn = 6).copy(
            state = JournalState.REVERTED,
            readback = Values.NEW,
            committedMs = 2_000L,
            revertedMs = 3_000L,
        )

        val entry = JournalEntry.of(record)

        assertThat(entry.status).isEqualTo(EntryStatus.RESTORED)
        assertThat(entry.timeMs).isEqualTo(3_000L)
    }

    @Test
    fun `a page lists entries newest first and clamps the size`() = runTest {
        val journal = FakeJournalStore()
        journal.begin(openRecord(action, txn = 1, begunMs = 1_000L))
        journal.begin(openRecord(action, txn = 2, begunMs = 2_000L, sim = 1))
        val history = JournalHistory(journal)

        val page = history.page(limit = 0)
        val all = history.page(limit = 10)

        assertThat(page.map { it.txn }).containsExactly(TxnId(2))
        assertThat(all.map { it.txn }).containsExactly(TxnId(2), TxnId(1)).inOrder()
    }

    @Test
    fun `observe maps the journal flow`() = runTest {
        val journal = FakeJournalStore()
        journal.begin(openRecord(action, txn = 1))
        val history = JournalHistory(journal)

        val entries = history.observe().first()

        assertThat(entries.single().status).isEqualTo(EntryStatus.NOT_FINISHED)
    }
}
