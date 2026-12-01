package dev.nightjar.mast.store.api

import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.TxnId
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeControlDaosTest {
    private val store = FakeStore()

    @Test
    fun baselineUpsertKeepsTheIdOfItsKey() = runTest {
        val dao = store.baselineDao
        val simId = store.eventDao.upsertSim(sim())
        val row = BaselineRow(
            simId = simId,
            plmn = "001-01",
            metric = "rsrp",
            bin = BaselineRow.GLOBAL_BIN,
            stats = Blob.EMPTY,
            learningState = "learning",
            learningDays = 1,
            updatedMs = 0,
        )
        val id = dao.upsert(row)
        assertThat(dao.upsert(row.copy(learningDays = 2))).isEqualTo(id)
        assertThat(dao.get(simId, "001-01", "rsrp", bin = BaselineRow.GLOBAL_BIN)?.learningDays).isEqualTo(2)
        dao.upsert(row.copy(metric = "paging"))
        assertThat(dao.forSim(simId, "001-01").map { it.metric }).containsExactly("paging", "rsrp").inOrder()
        assertFailsWith<IllegalArgumentException> { dao.upsert(row.copy(simId = 99)) }
    }

    @Test
    fun analyzerStateIsKeyedByAnalyzerAndSim() = runTest {
        val dao = store.analyzerStateDao
        val row = AnalyzerStateRow(analyzerId = "network_downgrade", simId = 2, analyzerVersion = 1, state = Blob.EMPTY, checkpointMs = 0)
        dao.upsert(row)
        dao.upsert(row.copy(simId = 1))
        dao.upsert(row.copy(simId = 1, checkpointMs = 5))
        assertThat(dao.forAnalyzer("network_downgrade").map { it.simId }).containsExactly(1L, 2L).inOrder()
        assertThat(dao.get("network_downgrade", 1)?.checkpointMs).isEqualTo(5)
        assertThat(dao.delete("network_downgrade", 1)).isTrue()
        assertThat(dao.delete("network_downgrade", 1)).isFalse()
        assertThat(dao.get("network_downgrade", 1)).isNull()
    }

    @Test
    fun policyStateOverridesAndTriggers() = runTest {
        val dao = store.policyDao
        dao.upsertState(PolicyStateRow(simId = 1, level = "balanced", updatedMs = 0))
        dao.upsertState(PolicyStateRow(simId = 1, level = "strict", updatedMs = 1))
        assertThat(dao.state(1)?.level).isEqualTo("strict")
        dao.upsertOverride(PolicyOverrideRow(simId = 1, featureId = "block_2g", value = "on", setMs = 0))
        dao.upsertOverride(PolicyOverrideRow(simId = 1, featureId = "block_2g", value = "off", setMs = 1))
        dao.observeOverrides().test {
            assertThat(awaitItem().single().value).isEqualTo("off")
            assertThat(dao.deleteOverride(1, "block_2g")).isTrue()
            assertThat(awaitItem()).isEmpty()
        }
        assertThat(dao.deleteOverride(1, "block_2g")).isFalse()
        val trigger = PolicyTriggerRow(kind = "place", config = "{}", overlay = "{}", enabled = true)
        val id = dao.insertTrigger(trigger)
        assertThat(dao.updateTrigger(trigger.copy(id = id, enabled = false))).isTrue()
        assertThat(dao.updateTrigger(trigger.copy(id = 99))).isFalse()
        dao.observeTriggers().test {
            assertThat(awaitItem().single().enabled).isFalse()
        }
        assertThat(dao.deleteTrigger(id)).isTrue()
        assertThat(dao.deleteTrigger(id)).isFalse()
    }

    @Test
    fun replaceDesiredStateSwapsEveryRowOfOneSim() = runTest {
        val dao = store.policyDao
        val row = DesiredStateRow(simId = 1, featureId = "block_2g", value = "on", source = "preset", computedMs = 0)
        dao.replaceDesiredState(1, listOf(row, row.copy(featureId = "a_feature")))
        dao.replaceDesiredState(2, listOf(row.copy(simId = 2)))
        dao.observeDesiredState(1).test {
            assertThat(awaitItem().map { it.featureId }).containsExactly("a_feature", "block_2g").inOrder()
            dao.replaceDesiredState(1, listOf(row.copy(value = "off")))
            assertThat(awaitItem().single().value).isEqualTo("off")
        }
        assertThat(dao.desiredState(2)).hasSize(1)
        assertFailsWith<IllegalArgumentException> { dao.replaceDesiredState(1, listOf(row.copy(simId = 2))) }
        assertThat(dao.desiredState(1).single().value).isEqualTo("off")
    }

    @Test
    fun journalKeepsTransactionIdsFromTwoToThe63UpAsUnsignedText() = runTest {
        val big = TxnId(Long.MIN_VALUE).toText()
        val max = TxnId(-1).toText()
        assertThat(big).isEqualTo("9223372036854775808")
        assertThat(max).isEqualTo("18446744073709551615")
        store.journalDao.begin(journal(big, begunMs = 1))
        store.journalDao.begin(journal(max, begunMs = 2).copy(revertOfTxn = big))
        assertThat(TxnId.parse(store.journalDao.get(max)!!.txnId)).isEqualTo(TxnId(-1))
        assertThat(TxnId.parse(store.journalDao.get(max)!!.revertOfTxn!!)).isEqualTo(TxnId(Long.MIN_VALUE))
        assertThat(store.journalDao.get(big)?.begunMs).isEqualTo(1L)
    }

    @Test
    fun journalTiesOnTimeOrderByNumberNotByText() = runTest {
        store.journalDao.begin(journal("100", begunMs = 5))
        store.journalDao.begin(journal("10", begunMs = 5))
        store.journalDao.begin(journal("9", begunMs = 5))
        assertThat(store.journalDao.unresolved().map { it.txnId }).containsExactly("9", "10", "100").inOrder()
        assertThat(store.journalDao.byFeature("block_2g").map { it.txnId }).containsExactly("100", "10", "9").inOrder()
    }

    @Test
    fun journalRejectsTxnIdsThatAreNotCanonicalText() = runTest {
        for (bad in listOf("07", "abc", "-1", "", " 1", "+1", "18446744073709551616")) {
            assertFailsWith<IllegalArgumentException>("begin \"$bad\"") { store.journalDao.begin(journal(bad, begunMs = 1)) }
            assertFailsWith<IllegalArgumentException>("update \"$bad\"") { store.journalDao.update(journal(bad, begunMs = 1)) }
        }
        assertThat(store.journalDao.unresolved()).isEmpty()
    }

    @Test
    fun journalRejectsABadRevertIdAndAnUnknownState() = runTest {
        store.journalDao.begin(journal("1", begunMs = 1))
        for (bad in listOf("07", "abc", "-1", "")) {
            assertFailsWith<IllegalArgumentException>("begin revert \"$bad\"") {
                store.journalDao.begin(journal("2", begunMs = 2).copy(revertOfTxn = bad))
            }
            assertFailsWith<IllegalArgumentException>("update revert \"$bad\"") {
                store.journalDao.update(journal("1", begunMs = 1).copy(revertOfTxn = bad))
            }
        }
        assertFailsWith<IllegalArgumentException> { store.journalDao.begin(journal("3", begunMs = 3, state = "unknown")) }
        assertFailsWith<IllegalArgumentException> { store.journalDao.begin(journal("3", begunMs = 3, state = "BEGUN")) }
        assertFailsWith<IllegalArgumentException> { store.journalDao.update(journal("1", begunMs = 1, state = "")) }
        assertThat(store.journalDao.get("1")?.state).isEqualTo(JournalState.BEGUN.key)
        assertThat(store.journalDao.get("2")).isNull()
        assertThat(store.journalDao.get("3")).isNull()
    }

    @Test
    fun journalListsUnresolvedTransactionsOldestFirst() = runTest {
        val dao = store.journalDao
        dao.begin(journal("2", begunMs = 20))
        dao.begin(journal("1", begunMs = 10))
        dao.begin(journal("3", begunMs = 30, state = JournalState.COMMITTED.key))
        assertThat(dao.unresolved().map { it.txnId }).containsExactly("1", "2").inOrder()
        assertFailsWith<IllegalArgumentException> { dao.begin(journal("1", begunMs = 40)) }
        assertThat(dao.update(journal("1", begunMs = 10, state = JournalState.COMMITTED.key))).isTrue()
        assertThat(dao.unresolved().map { it.txnId }).containsExactly("2")
        assertThat(dao.update(journal("9", begunMs = 1))).isFalse()
        assertFailsWith<IllegalArgumentException> { dao.begin(journal("4", begunMs = 50).copy(revertOfTxn = "999")) }
        assertThat(dao.get("4")).isNull()
        assertThat(dao.byFeature("block_2g").map { it.txnId }).containsExactly("3", "2", "1").inOrder()
        dao.observeRecent(1).test {
            assertThat(awaitItem().single().txnId).isEqualTo("3")
        }
    }

    @Test
    fun backupsReturnTheNewestPerPartition() = runTest {
        val dao = store.backupDao
        val backup = BackupRow(partition = "efs", sha256 = "00", sizeBytes = 1, tsMs = 10, location = "internal")
        val old = dao.insert(backup)
        val new = dao.insert(backup.copy(sha256 = "11", tsMs = 20))
        assertThat(dao.latest("efs")?.id).isEqualTo(new)
        assertThat(dao.latest("modem_config")).isNull()
        assertThat(dao.markVerified(old, 30)).isTrue()
        assertThat(dao.markExported(new, 40)).isTrue()
        assertThat(dao.markExported(99, 40)).isFalse()
        dao.observeAll().test {
            val rows = awaitItem()
            assertThat(rows.map { it.id }).containsExactly(new, old).inOrder()
            assertThat(rows.last().verifiedMs).isEqualTo(30)
            assertThat(rows.first().exportedMs).isEqualTo(40)
        }
    }
}
