package dev.nightjar.mast.store.radio

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.GapCause
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomModemHealthDaoTest {
    private lateinit var db: RadioTestDatabase
    private lateinit var dao: RoomModemHealthDao

    @Before
    fun setUp() {
        db = RadioTestDatabase.create()
        dao = db.modemHealthDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun upsertRatesReplacesTheSameTimeClassAndSim() = runTest {
        dao.upsertRates(
            listOf(
                ModemRateRow(tsMs = 0, msgClass = "diag_total", count = 1, bytes = 10),
                ModemRateRow(tsMs = 0, simId = SIM_A, msgClass = "diag_total", count = 2, bytes = 20),
                ModemRateRow(tsMs = 10_000, msgClass = "0x9E:0xB0C0", count = 3, bytes = 30),
            ),
        )
        dao.upsertRates(listOf(ModemRateRow(tsMs = 0, msgClass = "diag_total", count = 7, bytes = 70)))

        val all = dao.rates(fromMs = 0, toMs = 20_000)
        assertThat(all.map { Triple(it.tsMs, it.msgClass, it.simId) })
            .containsExactly(
                Triple(0L, "diag_total", ModemRateRow.MODEM_WIDE),
                Triple(0L, "diag_total", SIM_A),
                Triple(10_000L, "0x9E:0xB0C0", ModemRateRow.MODEM_WIDE),
            ).inOrder()
        assertThat(all.first().count).isEqualTo(7)
        assertThat(dao.rates(0, 20_000, msgClass = "0x9E:0xB0C0").single().bytes).isEqualTo(30)
        assertThat(dao.rates(0, 10_000).map { it.tsMs }).containsExactly(0L, 0L)
    }

    @Test
    fun upsertRateRollupsReplacesTheSameMinuteClassAndSim() = runTest {
        dao.upsertRateRollups(listOf(rollup(minute = 60_000, msgClass = "diag_total", count = 1)))
        dao.upsertRateRollups(listOf(rollup(minute = 60_000, msgClass = "diag_total", count = 9)))
        dao.upsertRateRollups(listOf(rollup(minute = 120_000, msgClass = "other", count = 2)))

        assertThat(dao.rateRollups(0, 180_000).map { it.count }).containsExactly(9, 2).inOrder()
        assertThat(dao.rateRollups(0, 180_000, msgClass = "other").single().minuteMs).isEqualTo(120_000)
    }

    @Test
    fun restartsInAHalfOpenRange() = runTest {
        val full = ModemRestartRow(
            tsMs = 100,
            reason = "test reason",
            ssrCount = 2,
            cellKey = "lte:001-01:100:1",
            crashMarkerRef = 5,
            eventId = 9,
        )
        val id = dao.insertRestart(full)
        dao.insertRestart(ModemRestartRow(tsMs = 200))

        val rows = dao.restarts(fromMs = 100, toMs = 200)
        assertThat(rows).containsExactly(full.copy(id = id))
    }

    @Test
    fun gapsOpenCloseAndOverlap() = runTest {
        val closed = dao.insertGap(MonitoringGapRow(startMs = 0, endMs = 100, cause = GapCause.REBOOT))
        val open = dao.insertGap(MonitoringGapRow(startMs = 500, cause = GapCause.BRIDGE_DOWN, simId = SIM_A))

        assertThat(dao.openGaps().map { it.id }).containsExactly(open)
        // A gap that ends exactly at the range start overlaps it, as in the fake.
        assertThat(dao.gaps(fromMs = 100, toMs = 600).map { it.id }).containsExactly(closed, open).inOrder()
        assertThat(dao.gaps(fromMs = 101, toMs = 500)).isEmpty()
        assertThat(dao.gaps(fromMs = 10_000, toMs = 20_000).map { it.id }).containsExactly(open)

        assertThat(dao.closeGap(open, endMs = 700)).isTrue()
        assertThat(dao.openGaps()).isEmpty()
        assertThat(dao.gaps(fromMs = 10_000, toMs = 20_000)).isEmpty()
        assertThat(dao.closeGap(id = 999, endMs = 1)).isFalse()
    }

    private fun rollup(minute: Long, msgClass: String, count: Int) =
        ModemRateRollupRow(minuteMs = minute, msgClass = msgClass, count = count, bytes = count.toLong())
}
