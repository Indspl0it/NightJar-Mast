package dev.nightjar.mast.enforcement.runtime

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * After a restart with the clock set back, new transaction IDs still go above every ID in the
 * journal, so the journal never refuses a new change as a repeat.
 */
class TxnIdSeedTest {
    private val log = FakeLog()

    @Test
    fun `after a restart with the clock set back the next ID is above the journal maximum`() = runTest {
        val journal = FakeJournalStore()
        // The highest ID was begun at a late time; a record with a lower ID has a later begin time,
        // as when the clock was set back in the earlier process. Both are read.
        journal.begin(record(txn = HIGH, begunMs = 50_000L))
        journal.begin(record(txn = HIGH - 7, begunMs = 90_000L))
        val ids = TxnIdSource()

        assertThat(ids.seedFrom(journal, log)).isTrue()
        val next = ids.next(wallMs = 1_000L)

        assertThat(next.value).isGreaterThan(HIGH)
        assertThat(ids.next(wallMs = 1_000L).value).isGreaterThan(next.value)
    }

    @Test
    fun `the whole journal is read, not only the first page`() = runTest {
        val journal = FakeJournalStore()
        // The highest ID sits behind more than one page of newer begin times.
        journal.begin(record(txn = HIGH, begunMs = 1L))
        repeat(PAGE_PLUS) { i -> journal.begin(record(txn = 10_000L + i, begunMs = 2L + i)) }
        val ids = TxnIdSource()

        ids.seedFrom(journal, log)

        assertThat(ids.next(wallMs = 1L).value).isGreaterThan(HIGH)
    }

    @Test
    fun `a journal is read once and a later clock time still wins`() = runTest {
        val inner = FakeJournalStore()
        inner.begin(record(txn = 5_000L, begunMs = 1L))
        var reads = 0
        val journal = object : JournalStore by inner {
            override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> {
                reads += 1
                return inner.newestFirst(limit, before)
            }
        }
        val ids = TxnIdSource()

        ids.seedFrom(journal, log)
        val readsAfterFirst = reads
        ids.seedFrom(journal, log)

        assertThat(reads).isEqualTo(readsAfterFirst)
        // The seed is a floor only: a clock time above it gives the clock-time ID.
        assertThat(ids.next(wallMs = 2_000L).value).isEqualTo(2_000_000L)
    }

    @Test
    fun `an unreadable journal leaves the source unseeded and the next call reads again`() = runTest {
        val inner = FakeJournalStore()
        inner.begin(record(txn = HIGH, begunMs = 1L))
        var fail = true
        val journal = object : JournalStore by inner {
            override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> {
                if (fail) error("disk read failed")
                return inner.newestFirst(limit, before)
            }
        }
        val ids = TxnIdSource()

        assertThat(ids.seedFrom(journal, log)).isFalse()
        assertThat(log.messages).hasSize(1)
        fail = false
        assertThat(ids.seedFrom(journal, log)).isTrue()

        assertThat(ids.next(wallMs = 1L).value).isGreaterThan(HIGH)
    }

    @Test
    fun `the runtime gives its first change an ID above the journal maximum`() = runTest {
        val rig = Rig()
        // An ID from an earlier process whose clock ran ahead of the clock now.
        val ahead = rig.clock.wallMs() * MICROS + AHEAD_MICROS
        rig.journal.begin(record(txn = ahead, begunMs = rig.clock.wallMs()))
        rig.journal.transition(TxnId(ahead), JournalState.COMMITTED, rig.clock.wallMs(), readback = Values.NEW)
        val action = FakeAction(FakeDevice())

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat((outcome as TransactionOutcome.Committed).txn.value).isGreaterThan(ahead)
    }

    private fun record(txn: Long, begunMs: Long): JournalRecord = JournalRecord(
        txnId = TxnId(txn),
        featureId = "block_3g",
        actionId = "block_3g_action",
        mechanism = FakeAction.MECHANISM,
        target = "block_3g/sim0",
        sim = SimSlot(0),
        prevValue = Values.PREV,
        newValue = Values.NEW,
        state = JournalState.BEGUN,
        trigger = "policy",
        begunMs = begunMs,
    )

    private companion object {
        const val HIGH: Long = 9_000_000_000_000L
        const val PAGE_PLUS: Int = 250
        const val MICROS: Long = 1_000L
        const val AHEAD_MICROS: Long = 1_000_000_000L
    }
}
