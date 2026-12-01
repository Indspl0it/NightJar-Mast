package dev.nightjar.mast.store.control

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomJournalDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomJournalDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        dao = db.journalDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun beginStoresEveryColumnAndGetReadsItBack() = runTest {
        val row = journal("1", begunMs = 100).copy(
            prevAbsent = true,
            readback = Blob.of(byteArrayOf(8)),
            risky = true,
            watchdogUntilMs = 400,
            abortReason = null,
        )
        dao.begin(row)
        assertThat(dao.get("1")).isEqualTo(row)
        assertThat(dao.get("999")).isNull()
    }

    @Test
    fun beginWithAnExistingTxnIdThrowsAndKeepsTheFirstRow() = runTest {
        dao.begin(journal("1", begunMs = 100))
        assertFailsWith<IllegalArgumentException> {
            dao.begin(journal("1", begunMs = 200, featureId = "other"))
        }
        assertThat(dao.get("1")?.begunMs).isEqualTo(100)
    }

    @Test
    fun journalKeepsTransactionIdsFromTwoToThe63UpAsUnsignedText() = runTest {
        val big = TxnId(Long.MIN_VALUE).toText()
        val max = TxnId(-1).toText()
        assertThat(big).isEqualTo("9223372036854775808")
        assertThat(max).isEqualTo("18446744073709551615")
        dao.begin(journal(big, begunMs = 1))
        dao.begin(journal(max, begunMs = 2).copy(revertOfTxn = big))
        assertThat(TxnId.parse(dao.get(max)!!.txnId)).isEqualTo(TxnId(-1))
        assertThat(TxnId.parse(dao.get(max)!!.revertOfTxn!!)).isEqualTo(TxnId(Long.MIN_VALUE))
        assertThat(dao.get(big)?.begunMs).isEqualTo(1L)
    }

    @Test
    fun journalTiesOnTimeOrderByNumberNotByText() = runTest {
        dao.begin(journal("100", begunMs = 5))
        dao.begin(journal("10", begunMs = 5))
        dao.begin(journal("9", begunMs = 5))
        assertThat(dao.unresolved().map { it.txnId }).containsExactly("9", "10", "100").inOrder()
        assertThat(dao.byFeature("block_2g").map { it.txnId }).containsExactly("100", "10", "9").inOrder()
    }

    @Test
    fun journalRejectsTxnIdsThatAreNotCanonicalText() = runTest {
        for (bad in listOf("07", "abc", "-1", "", " 1", "+1", "18446744073709551616")) {
            assertFailsWith<IllegalArgumentException>("begin \"$bad\"") { dao.begin(journal(bad, begunMs = 1)) }
            assertFailsWith<IllegalArgumentException>("update \"$bad\"") { dao.update(journal(bad, begunMs = 1)) }
        }
        assertThat(dao.unresolved()).isEmpty()
    }

    @Test
    fun journalRejectsABadRevertIdAndAnUnknownState() = runTest {
        dao.begin(journal("1", begunMs = 1))
        for (bad in listOf("07", "abc", "-1", "")) {
            assertFailsWith<IllegalArgumentException>("begin revert \"$bad\"") {
                dao.begin(journal("2", begunMs = 2).copy(revertOfTxn = bad))
            }
            assertFailsWith<IllegalArgumentException>("update revert \"$bad\"") {
                dao.update(journal("1", begunMs = 1).copy(revertOfTxn = bad))
            }
        }
        assertFailsWith<IllegalArgumentException> { dao.begin(journal("3", begunMs = 3, state = "unknown")) }
        assertFailsWith<IllegalArgumentException> { dao.begin(journal("3", begunMs = 3, state = "BEGUN")) }
        assertFailsWith<IllegalArgumentException> { dao.update(journal("1", begunMs = 1, state = "")) }
        assertThat(dao.get("1")?.state).isEqualTo(JournalState.BEGUN.key)
        assertThat(dao.get("2")).isNull()
        assertThat(dao.get("3")).isNull()
    }

    @Test
    fun unresolvedReturnsOnlyBegunTransactionsOldestFirst() = runTest {
        dao.begin(journal("13", begunMs = 300))
        dao.begin(journal("11", begunMs = 100))
        dao.begin(journal("12", begunMs = 100))
        dao.begin(journal("20", begunMs = 50, state = JournalState.COMMITTED.key))
        dao.begin(journal("21", begunMs = 60, state = JournalState.ABORTED.key))

        assertThat(dao.unresolved().map { it.txnId }).containsExactly("11", "12", "13").inOrder()
    }

    @Test
    fun updateResolvesABegunTransaction() = runTest {
        val row = journal("1", begunMs = 100)
        dao.begin(row)
        val committed = row.copy(state = JournalState.COMMITTED.key, readback = Blob.of(byteArrayOf(8)), committedMs = 150)

        assertThat(dao.update(committed)).isTrue()
        assertThat(dao.get("1")).isEqualTo(committed)
        assertThat(dao.unresolved()).isEmpty()
    }

    @Test
    fun updateOfAnUnknownTxnReturnsFalseAndInsertsNothing() = runTest {
        assertThat(dao.update(journal("999", begunMs = 100))).isFalse()
        assertThat(dao.get("999")).isNull()
    }

    @Test
    fun revertMustPointAtAnExistingTransaction() = runTest {
        dao.begin(journal("1", begunMs = 100, state = JournalState.COMMITTED.key))
        dao.begin(journal("2", begunMs = 200, revertOfTxn = "1"))
        assertThat(dao.get("2")?.revertOfTxn).isEqualTo("1")

        assertFailsWith<SQLiteConstraintException> {
            dao.begin(journal("3", begunMs = 300, revertOfTxn = "999"))
        }
        assertThat(dao.get("3")).isNull()
    }

    @Test
    fun byFeatureReturnsTheFeatureNewestFirst() = runTest {
        dao.begin(journal("1", begunMs = 100))
        dao.begin(journal("2", begunMs = 300))
        dao.begin(journal("3", begunMs = 200))
        dao.begin(journal("30", begunMs = 400, featureId = "other"))

        assertThat(dao.byFeature("block_2g").map { it.txnId }).containsExactly("2", "3", "1").inOrder()
    }

    @Test
    fun observeRecentEmitsTheNewestRowsUpToTheLimit() = runTest {
        dao.observeRecent(limit = 2).test {
            assertThat(awaitItem()).isEmpty()
            dao.begin(journal("1", begunMs = 100))
            assertThat(awaitItem().map { it.txnId }).containsExactly("1")
            dao.begin(journal("2", begunMs = 200))
            assertThat(awaitItem().map { it.txnId }).containsExactly("2", "1").inOrder()
            dao.begin(journal("3", begunMs = 300))
            assertThat(awaitItem().map { it.txnId }).containsExactly("3", "2").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun begunBetweenReturnsTheHalfOpenRangeOldestFirstUpToTheLimit() = runTest {
        dao.begin(journal("1", begunMs = 100))
        dao.begin(journal("2", begunMs = 300))
        dao.begin(journal("3", begunMs = 200))
        dao.begin(journal("4", begunMs = 400))
        dao.begin(journal("5", begunMs = 99))

        assertThat(dao.begunBetween(100, 400, limit = 10).map { it.txnId }).containsExactly("1", "3", "2").inOrder()
        assertThat(dao.begunBetween(100, 400, limit = 2).map { it.txnId }).containsExactly("1", "3").inOrder()
        assertThat(dao.begunBetween(100, 400, limit = 0)).isEmpty()
        assertThat(dao.begunBetween(500, 600, limit = 10)).isEmpty()
    }
}
