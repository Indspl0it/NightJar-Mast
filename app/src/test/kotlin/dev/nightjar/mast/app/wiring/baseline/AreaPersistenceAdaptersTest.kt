package dev.nightjar.mast.app.wiring.baseline

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.area.AreaDay
import dev.nightjar.mast.baseline.area.AreaRef
import dev.nightjar.mast.baseline.store.HeldRow
import dev.nightjar.mast.store.api.AreaDayRef
import dev.nightjar.mast.store.api.AreaDayRow
import dev.nightjar.mast.store.api.AreaLearningDao
import dev.nightjar.mast.store.api.BaselineHeldDao
import dev.nightjar.mast.store.api.BaselineHeldRow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class AreaPersistenceAdaptersTest {

    private class RecordingAreaDao : AreaLearningDao {
        var rows = listOf<AreaDayRow>()
        var appliedDeletes = listOf<AreaDayRef>()
        var appliedInserts = listOf<AreaDayRow>()
        var deletedSim: String? = null
        var purged: Pair<Collection<String>, Long>? = null

        override suspend fun forSim(iccidHash: String): List<AreaDayRow> = rows.filter { it.iccidHash == iccidHash }

        override suspend fun apply(deleteAreas: Collection<AreaDayRef>, inserts: Collection<AreaDayRow>) {
            appliedDeletes = deleteAreas.toList()
            appliedInserts = inserts.toList()
        }

        override suspend fun deleteSim(iccidHash: String): Int {
            deletedSim = iccidHash
            return 3
        }

        override suspend fun purge(keepSims: Collection<String>, beforeDay: Long): Int {
            purged = keepSims to beforeDay
            return 4
        }
    }

    private class RecordingHeldDao : BaselineHeldDao {
        var rows = listOf<BaselineHeldRow>()
        var deleted = listOf<Long>()
        var written = listOf<BaselineHeldRow>()

        override suspend fun apply(deleteIds: Collection<Long>, upserts: Collection<BaselineHeldRow>) {
            deleted = deleteIds.toList()
            written = upserts.toList()
        }

        override suspend fun all(): List<BaselineHeldRow> = rows
    }

    @Test
    fun `area days map both ways`() = runTest {
        val dao = RecordingAreaDao()
        dao.rows = listOf(AreaDayRow("a", "gps:ezs42", 5L), AreaDayRow("b", "gps:ezs42", 6L))
        val persistence = DaoAreaLearningPersistence(dao)

        assertThat(persistence.loadSim("a")).containsExactly(AreaDay("a", "gps:ezs42", 5L))

        persistence.apply(listOf(AreaRef("a", "gps:u4pru")), listOf(AreaDay("a", "tower:001-01:5", 9L)))

        assertThat(dao.appliedDeletes).containsExactly(AreaDayRef("a", "gps:u4pru"))
        assertThat(dao.appliedInserts).containsExactly(AreaDayRow("a", "tower:001-01:5", 9L))
    }

    @Test
    fun `delete and purge pass through with their result`() = runTest {
        val dao = RecordingAreaDao()
        val persistence = DaoAreaLearningPersistence(dao)

        assertThat(persistence.deleteSim("a")).isEqualTo(3)
        assertThat(persistence.purge(setOf("k"), 77L)).isEqualTo(4)

        assertThat(dao.deletedSim).isEqualTo("a")
        assertThat(dao.purged).isEqualTo(setOf("k") to 77L)
    }

    @Test
    fun `a held row keeps every field through the store and back`() = runTest {
        val dao = RecordingHeldDao()
        val persistence = DaoHeldSamplePersistence(dao)
        val row = HeldRow(
            id = 12L,
            iccidHash = "sim",
            kind = HeldRow.KIND_TRIALS,
            plmn = "001-01",
            metric = "identity_exposure_per_connection",
            cluster = "lte:001-01:enb:1",
            a = 100L,
            b = 1L,
            c = 2L,
            tainted = true,
            waitingFor = listOf(7L, 9L),
        )

        persistence.apply(listOf(3L, 4L), listOf(row))
        dao.rows = dao.written

        assertThat(dao.deleted).containsExactly(3L, 4L).inOrder()
        assertThat(dao.written.single().waitingFor).isEqualTo("7,9")
        val back = persistence.loadAll().single()
        assertThat(back.id).isEqualTo(12L)
        assertThat(back.iccidHash).isEqualTo("sim")
        assertThat(back.kind).isEqualTo(HeldRow.KIND_TRIALS)
        assertThat(back.plmn).isEqualTo("001-01")
        assertThat(back.metric).isEqualTo("identity_exposure_per_connection")
        assertThat(back.cluster).isEqualTo("lte:001-01:enb:1")
        assertThat(listOf(back.a, back.b, back.c)).containsExactly(100L, 1L, 2L).inOrder()
        assertThat(back.tainted).isTrue()
        assertThat(back.waitingFor).containsExactly(7L, 9L).inOrder()
    }

    @Test
    fun `an incident list with a damaged part keeps the parts that are numbers`() {
        val stored = BaselineHeldRow(1L, "sim", 0, "001-01", "m", null, 1L, 1L, 0L, false, "7,x,,9, 11 ")

        assertThat(DaoHeldSamplePersistence.toHeld(stored).waitingFor).containsExactly(7L, 9L, 11L).inOrder()
    }

    @Test
    fun `an empty incident list gives no incident and a null cluster stays null`() {
        val stored = BaselineHeldRow(1L, "sim", 0, "001-01", "m", null, 1L, 1L, 0L, false, "")

        val held = DaoHeldSamplePersistence.toHeld(stored)

        assertThat(held.waitingFor).isEmpty()
        assertThat(held.cluster).isNull()
    }
}
