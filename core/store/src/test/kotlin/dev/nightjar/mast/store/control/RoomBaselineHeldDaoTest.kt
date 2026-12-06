package dev.nightjar.mast.store.control

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.BaselineHeldRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomBaselineHeldDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomBaselineHeldDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        dao = db.baselineHeldDao()
    }

    @After
    fun tearDown() = db.close()

    private fun row(id: Long, cluster: String? = null, tainted: Boolean = false, waiting: String = "7") =
        BaselineHeldRow(
            id = id,
            iccidHash = "sim-a",
            kind = 1,
            plmn = "001-01",
            metric = "identity_exposure_per_connection",
            cluster = cluster,
            valueA = 1_000L + id,
            valueB = 1L,
            valueC = 2L,
            tainted = tainted,
            waitingFor = waiting,
        )

    @Test
    fun aRowComesBackWithEveryField() = runTest {
        val written = row(5, cluster = "lte:001-01:enb:1", tainted = true, waiting = "7,8")
        dao.apply(emptyList(), listOf(written))

        assertThat(dao.all()).containsExactly(written)
    }

    @Test
    fun aNullClusterStaysNull() = runTest {
        dao.apply(emptyList(), listOf(row(1)))

        assertThat(dao.all().single().cluster).isNull()
    }

    @Test
    fun allGivesTheRowsInIdOrder() = runTest {
        dao.apply(emptyList(), listOf(row(9), row(3), row(5)))

        assertThat(dao.all().map { it.id }).containsExactly(3L, 5L, 9L).inOrder()
    }

    @Test
    fun anUpsertReplacesTheRowWithTheSameId() = runTest {
        dao.apply(emptyList(), listOf(row(1, waiting = "7,8")))
        dao.apply(emptyList(), listOf(row(1, tainted = true, waiting = "8")))

        val rows = dao.all()
        assertThat(rows).hasSize(1)
        assertThat(rows.single().tainted).isTrue()
        assertThat(rows.single().waitingFor).isEqualTo("8")
    }

    @Test
    fun deletesRunBeforeUpsertsSoAnIdCanBeReused() = runTest {
        dao.apply(emptyList(), listOf(row(1, waiting = "7")))

        dao.apply(listOf(1L), listOf(row(1, waiting = "9")))

        assertThat(dao.all().single().waitingFor).isEqualTo("9")
    }

    @Test
    fun deletingAnIdThatHasNoRowIsNotAnError() = runTest {
        dao.apply(listOf(404L), emptyList())

        assertThat(dao.all()).isEmpty()
    }

    @Test
    fun manyIdsAndRowsGoInOneCallPastTheVariableLimit() = runTest {
        val rows = (1L..2_000L).map { row(it) }
        dao.apply(emptyList(), rows)
        assertThat(dao.all()).hasSize(2_000)

        dao.apply((1L..1_500L).toList(), emptyList())

        assertThat(dao.all().map { it.id }).containsExactlyElementsIn(1_501L..2_000L)
    }
}
