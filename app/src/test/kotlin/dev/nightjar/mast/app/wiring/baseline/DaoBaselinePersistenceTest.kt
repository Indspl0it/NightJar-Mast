package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.store.MissingSimRowsException
import dev.nightjar.mast.baseline.store.StoredBin
import dev.nightjar.mast.baseline.store.StoredBinRef
import dev.nightjar.mast.store.api.BaselineBinDao
import dev.nightjar.mast.store.api.BaselineDao
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.SimLastUpdate
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DaoBaselinePersistenceTest {
    /** The baselines table and the SIM rows, keyed like the real table. */
    private class FakeDao : BaselineBinDao, BaselineDao {
        val sims = mutableMapOf(SIM_A to 1L, SIM_B to 2L)
        val rows = LinkedHashMap<List<Any>, BaselineRow>()
        var transactions = 0
        var fullReads = 0
        var pointReads = 0

        override suspend fun simIdForHash(iccidHash: String): Long? = sims[iccidHash]

        override suspend fun upsertAll(rows: List<BaselineRow>) {
            transactions++
            rows.forEach { this.rows[listOf(it.simId, it.plmn, it.metric, it.areaKey, it.bin)] = it }
        }

        override suspend fun forSimAllNetworks(simId: Long): List<BaselineRow> {
            fullReads++
            return rows.values.filter { it.simId == simId }
        }

        override suspend fun deleteForSim(simId: Long): Int {
            val doomed = rows.filterValues { it.simId == simId }.keys
            doomed.forEach { rows.remove(it) }
            return doomed.size
        }

        override suspend fun lastUpdates(): List<SimLastUpdate> = rows.values.groupBy { it.simId }.map { (id, list) ->
            SimLastUpdate(id, sims.entries.first { it.value == id }.key, list.maxOf { it.updatedMs })
        }

        override suspend fun upsert(row: BaselineRow): Long {
            upsertAll(listOf(row))
            return 1L
        }

        override suspend fun get(simId: Long, plmn: String, metric: String, areaKey: String, bin: Int): BaselineRow? {
            pointReads++
            return rows[listOf(simId, plmn, metric, areaKey, bin)]
        }

        override suspend fun forSim(simId: Long, plmn: String): List<BaselineRow> =
            rows.values.filter { it.simId == simId && it.plmn == plmn }
    }

    private fun bin(hash: String, bin: Int, updatedMs: Long = 100, plmn: String = "001-01") = StoredBin(
        iccidHash = hash,
        plmn = plmn,
        metric = "si_rereads_per_hour",
        areaKey = "",
        bin = bin,
        stats = byteArrayOf(bin.toByte(), 7),
        learningState = "ready",
        learningDays = 9,
        updatedMs = updatedMs,
    )

    private fun persistence(dao: FakeDao) = DaoBaselinePersistence(dao, dao)

    @Test
    fun `bins round-trip through the table on every network`() = runTest {
        val dao = FakeDao()
        val db = persistence(dao)
        db.upsert(listOf(bin(SIM_A, 1), bin(SIM_A, 2, plmn = "001-02"), bin(SIM_B, 3)))
        assertEquals(1, dao.transactions)
        val loaded = db.load(SIM_A).sortedBy { it.bin }
        assertEquals(listOf(1, 2), loaded.map { it.bin })
        assertEquals(listOf("001-01", "001-02"), loaded.map { it.plmn })
        assertContentEquals(byteArrayOf(1, 7), loaded.first().stats)
        assertEquals("ready", loaded.first().learningState)
        assertEquals(9, loaded.first().learningDays)
        assertEquals(SIM_A, loaded.first().iccidHash)
    }

    @Test
    fun `a sim with no row writes the others and names only the missing sim`() = runTest {
        val dao = FakeDao()
        val db = persistence(dao)
        val error = assertFailsWith<MissingSimRowsException> {
            db.upsert(listOf(bin(SIM_A, 1), bin(SIM_C, 2), bin(SIM_C, 3)))
        }
        assertEquals(setOf(SIM_C), error.missingSims)
        assertEquals(1, db.load(SIM_A).size, "the SIM with a row is committed")
        dao.sims[SIM_C] = 3
        db.upsert(listOf(bin(SIM_C, 2), bin(SIM_C, 3)))
        assertEquals(2, db.load(SIM_C).size)
        assertEquals(1, db.load(SIM_A).size)
    }

    @Test
    fun `only missing sims gives no write and names them all`() = runTest {
        val dao = FakeDao()
        val db = persistence(dao)
        val error = assertFailsWith<MissingSimRowsException> { db.upsert(listOf(bin(SIM_C, 1))) }
        assertEquals(setOf(SIM_C), error.missingSims)
        assertEquals(0, dao.transactions)
    }

    @Test
    fun `load bins reads only the asked addresses by row key`() = runTest {
        val dao = FakeDao()
        val db = persistence(dao)
        db.upsert(listOf(bin(SIM_A, 1), bin(SIM_A, 2), bin(SIM_A, 3, plmn = "001-02")))
        val refs = listOf(
            StoredBinRef("001-01", "si_rereads_per_hour", "", 2),
            StoredBinRef("001-02", "si_rereads_per_hour", "", 3),
            StoredBinRef("001-01", "si_rereads_per_hour", "", 9),
            StoredBinRef("001-01", "si_rereads_per_hour", "", 2),
        )
        val found = db.loadBins(SIM_A, refs).sortedBy { it.bin }
        assertEquals(listOf(2, 3), found.map { it.bin })
        assertEquals(SIM_A, found.first().iccidHash)
        assertEquals(0, dao.fullReads, "no read of the whole SIM")
        assertEquals(3, dao.pointReads, "one read per distinct address")
        assertTrue(db.loadBins(SIM_C, refs).isEmpty(), "no SIM row: nothing saved")
        assertTrue(db.loadBins(SIM_A, emptyList()).isEmpty())
    }

    @Test
    fun `delete and last updates use the hash`() = runTest {
        val dao = FakeDao()
        val db = persistence(dao)
        db.upsert(listOf(bin(SIM_A, 1, updatedMs = 10), bin(SIM_A, 2, updatedMs = 30), bin(SIM_B, 1, updatedMs = 20)))
        assertEquals(mapOf(SIM_A to 30L, SIM_B to 20L), db.lastUpdates())
        assertEquals(2, db.deleteSim(SIM_A))
        assertTrue(db.load(SIM_A).isEmpty())
        assertEquals(0, db.deleteSim(SIM_C), "no SIM row: nothing to delete")
        assertTrue(db.load(SIM_C).isEmpty())
        db.upsert(emptyList())
        assertEquals(1, dao.transactions, "an empty save writes nothing")
    }

    private companion object {
        const val SIM_A = "aaaa456789abcdef0123456789abcdef"
        const val SIM_B = "bbbb456789abcdef0123456789abcdef"
        const val SIM_C = "cccc456789abcdef0123456789abcdef"
    }
}
