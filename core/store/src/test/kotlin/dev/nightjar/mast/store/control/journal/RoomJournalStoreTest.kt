package dev.nightjar.mast.store.control.journal

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.control.ControlTestDatabase
import dev.nightjar.mast.store.control.journal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomJournalStoreTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var store: RoomJournalStore
    private val sync = FakeSync()
    private var now = 10_000L

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        store = RoomJournalStore(db.journalDao(), sync) { now }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `begin persists every field, syncs, and get reads it back`() = runTest {
        val first = record(1)
        val second = record(2, begunMs = 2_000L).copy(
            sim = SimSlot.DEVICE,
            prevValue = null,
            prevAbsent = true,
            newValue = "",
            risky = true,
            watchdogUntilMs = 20_000L,
            revertOf = TxnId(1),
        )

        assertThat(store.begin(first)).isTrue()
        assertThat(store.begin(second)).isTrue()

        assertThat(store.get(TxnId(1))).isEqualTo(first)
        assertThat(store.get(TxnId(2))).isEqualTo(second)
        assertThat(store.get(TxnId(3))).isNull()
        assertThat(sync.calls).isEqualTo(2)
    }

    @Test
    fun `transaction ids above two to the 63 survive the round trip`() = runTest {
        val big = record(0).copy(txnId = TxnId(-1L))

        assertThat(store.begin(big)).isTrue()

        assertThat(store.get(TxnId(-1L))).isEqualTo(big)
    }

    @Test
    fun `begin refuses a record that is not begun, a zero, a repeated id or an unknown revert target`() = runTest {
        assertThat(store.begin(record(1).copy(state = JournalState.ABORTED, abortReason = "x"))).isFalse()
        assertThat(store.begin(record(1).copy(txnId = TxnId(0)))).isFalse()
        assertThat(store.begin(record(1))).isTrue()
        assertThat(store.begin(record(1).copy(featureId = "other"))).isFalse()
        assertThat(store.begin(record(2).copy(revertOf = TxnId(99)))).isFalse()

        assertThat(store.get(TxnId(1))?.featureId).isEqualTo("block_2g")
        assertThat(store.get(TxnId(2))).isNull()
    }

    @Test
    fun `a begin that cannot be made durable returns false and closes the record`() = runTest {
        sync.ok = false

        assertThat(store.begin(record(1))).isFalse()

        val stored = store.get(TxnId(1))
        assertThat(stored?.state).isEqualTo(JournalState.ABORTED)
        assertThat(stored?.abortReason).isEqualTo(RoomJournalStore.NOT_DURABLE)
        assertThat(store.unresolved()).isEmpty()
    }

    @Test
    fun `transitions follow the allowed state changes`() = runTest {
        store.begin(record(1))
        store.begin(record(2))
        store.begin(record(3))

        assertThat(store.transition(TxnId(1), JournalState.COMMITTED, 3_000L, readback = "02")).isTrue()
        assertThat(store.transition(TxnId(1), JournalState.ABORTED, 3_100L, abortReason = "late")).isFalse()
        assertThat(store.transition(TxnId(1), JournalState.REVERTED, 4_000L, readback = "01")).isTrue()
        assertThat(store.transition(TxnId(1), JournalState.COMMITTED, 5_000L)).isFalse()
        assertThat(store.transition(TxnId(2), JournalState.FAILED, 3_000L, readback = "ff", abortReason = "bad"))
            .isTrue()
        assertThat(store.transition(TxnId(3), JournalState.BEGUN, 3_000L)).isFalse()
        assertThat(store.transition(TxnId(9), JournalState.COMMITTED, 3_000L)).isFalse()

        val reverted = store.get(TxnId(1))
        assertThat(reverted?.state).isEqualTo(JournalState.REVERTED)
        assertThat(reverted?.committedMs).isEqualTo(3_000L)
        assertThat(reverted?.revertedMs).isEqualTo(4_000L)
        assertThat(reverted?.readback).isEqualTo("01")
        val failed = store.get(TxnId(2))
        assertThat(failed?.abortReason).isEqualTo("bad")
        assertThat(failed?.readback).isEqualTo("ff")
    }

    @Test
    fun `a failed change can be marked reverted once and an aborted one cannot`() = runTest {
        store.begin(record(1))
        store.begin(record(2))
        store.transition(TxnId(1), JournalState.FAILED, 3_000L, readback = "ff", abortReason = "bad")
        store.transition(TxnId(2), JournalState.ABORTED, 3_000L, abortReason = "none")

        assertThat(store.transition(TxnId(1), JournalState.REVERTED, 4_000L, readback = "01")).isTrue()
        assertThat(store.transition(TxnId(1), JournalState.REVERTED, 5_000L, readback = "01")).isFalse()
        assertThat(store.transition(TxnId(2), JournalState.REVERTED, 4_000L, readback = "01")).isFalse()

        assertThat(store.get(TxnId(1))?.state).isEqualTo(JournalState.REVERTED)
        assertThat(store.get(TxnId(1))?.revertedMs).isEqualTo(4_000L)
    }

    @Test
    fun `an abort without a reason or a read-back that is not hex changes nothing`() = runTest {
        store.begin(record(1))

        assertThat(store.transition(TxnId(1), JournalState.ABORTED, 3_000L)).isFalse()
        assertThat(store.transition(TxnId(1), JournalState.COMMITTED, 3_000L, readback = "XY")).isFalse()

        assertThat(store.get(TxnId(1))?.state).isEqualTo(JournalState.BEGUN)
    }

    @Test
    fun `a transition that cannot be made durable throws`() = runTest {
        store.begin(record(1))
        sync.ok = false

        assertFailsWith<IOException> { store.transition(TxnId(1), JournalState.COMMITTED, 3_000L) }
    }

    @Test
    fun `unresolved holds open records and watched risky commits, oldest first`() = runTest {
        store.begin(record(1, begunMs = 3_000L))
        store.begin(record(2, begunMs = 1_000L).copy(risky = true, watchdogUntilMs = 20_000L))
        store.transition(TxnId(2), JournalState.COMMITTED, 1_500L)
        store.begin(record(3, begunMs = 2_000L).copy(risky = true, watchdogUntilMs = 5_000L))
        store.transition(TxnId(3), JournalState.COMMITTED, 2_500L)
        store.begin(record(4, begunMs = 500L))
        store.transition(TxnId(4), JournalState.COMMITTED, 600L)

        assertThat(store.unresolved().map { it.txnId }).containsExactly(TxnId(2), TxnId(1)).inOrder()

        now = 30_000L
        assertThat(store.unresolved().map { it.txnId }).containsExactly(TxnId(1))
    }

    @Test
    fun `newest first pages with a cursor`() = runTest {
        for (i in 1L..5L) store.begin(record(i, begunMs = i * 1_000L))

        val first = store.newestFirst(2)
        val second = store.newestFirst(2, before = first.last().txnId)

        assertThat(first.map { it.txnId }).containsExactly(TxnId(5), TxnId(4)).inOrder()
        assertThat(second.map { it.txnId }).containsExactly(TxnId(3), TxnId(2)).inOrder()
        assertThat(store.newestFirst(2, before = TxnId(99))).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.newestFirst(0) }
    }

    @Test
    fun `observe emits the list and each change`() = runTest {
        store.observe(10).test {
            assertThat(awaitItem()).isEmpty()
            store.begin(record(1))
            assertThat(awaitItem().single().txnId).isEqualTo(TxnId(1))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a corrupt row is never hidden from get and unresolved, and is left out of the history`() = runTest {
        // A previous value next to "absent" breaks the record rules.
        db.journalDao().begin(journal("7", begunMs = 100).copy(prevAbsent = true, prevValue = Blob.of(byteArrayOf(1))))

        assertFailsWith<IllegalStateException> { store.get(TxnId(7)) }
        assertFailsWith<IllegalStateException> { store.unresolved() }
        assertThat(store.newestFirst(10)).isEmpty()
    }

    @Test
    fun `the checkpoint sync succeeds on the database and fails on an error`() = runTest {
        val good = CheckpointJournalSync({ db.openHelper.writableDatabase }, Dispatchers.Unconfined)
        val broken = CheckpointJournalSync({ error("closed") }, Dispatchers.Unconfined)

        assertThat(good.sync()).isTrue()
        assertThat(broken.sync()).isFalse()
    }

    @Test
    fun `hex text maps to bytes and back`() {
        assertThat(JournalMapping.hexToBytes("00ff7f80").toList())
            .containsExactly(0.toByte(), (-1).toByte(), 0x7f.toByte(), (-128).toByte()).inOrder()
        assertThat(JournalMapping.hexToBytes("")).isEmpty()
        assertFailsWith<IllegalArgumentException> { JournalMapping.hexToBytes("0F") }
    }

    private fun record(txn: Long, begunMs: Long = 1_000L): JournalRecord = JournalRecord(
        txnId = TxnId(txn),
        featureId = "block_2g",
        actionId = "block_2g_action",
        mechanism = "allowed_network_types",
        target = "block_2g/sim0",
        sim = SimSlot(0),
        prevValue = "01",
        newValue = "02",
        state = JournalState.BEGUN,
        trigger = "policy",
        begunMs = begunMs,
    )

    private class FakeSync : JournalSync {
        var ok: Boolean = true
        var calls: Int = 0

        override suspend fun sync(): Boolean {
            calls += 1
            return ok
        }
    }
}
