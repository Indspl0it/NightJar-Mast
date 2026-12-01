package dev.nightjar.mast.app.wiring.recorder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.GapCause
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ServingGapRestartTest {
    private val lookup = RowSimIdLookup()
    private val sims = SimIdTable(lookup)
    private val health = MemoryModemHealthDao()

    private suspend fun newWriter(): StoreServingSampleWriter {
        sims.set(
            lookup,
            listOf(SimRow(id = 7, iccidHash = "h7", slot = 0, chipColor = "sim_a", firstSeenMs = 1L, lastSeenMs = 1L)),
        )
        return StoreServingSampleWriter(RecordingBatchingWriter(), MemoryCellDao(), MemoryTowerDao(), sims, health)
    }

    @Test
    fun `a gap left open by an earlier run is kept, not duplicated`() = runTest {
        health.gaps += MonitoringGapRow(startMs = 100L, cause = GapCause.APP_KILLED, simId = 7L)

        newWriter().gapOpened(SimSlot(0), tsMs = 500L, cause = GapCause.NO_SERVICE)

        assertThat(health.gaps).hasSize(1)
    }

    @Test
    fun `a gap of any cause closes when the SIM is seen again after a restart`() = runTest {
        health.gaps += MonitoringGapRow(startMs = 100L, cause = GapCause.APP_KILLED, simId = 7L)

        newWriter().gapClosed(SimSlot(0), tsMs = 900L)

        assertThat(health.openGaps()).isEmpty()
        assertThat(health.closedAt[1L]).isEqualTo(900L)
    }

    @Test
    fun `open then close in one run closes the gap once`() = runTest {
        val writer = newWriter()

        writer.gapOpened(SimSlot(0), tsMs = 100L, cause = GapCause.NO_SERVICE)
        writer.gapOpened(SimSlot(0), tsMs = 150L, cause = GapCause.NO_SERVICE)
        writer.gapClosed(SimSlot(0), tsMs = 300L)

        assertThat(health.gaps).hasSize(1)
        assertThat(health.closedAt).containsExactly(1L, 300L)
    }

    @Test
    fun `extra open rows of the same SIM are closed and device-wide gaps stay open`() = runTest {
        health.gaps += MonitoringGapRow(startMs = 100L, cause = GapCause.APP_KILLED, simId = 7L)
        health.gaps += MonitoringGapRow(startMs = 200L, cause = GapCause.NO_SERVICE, simId = 7L)
        health.gaps += MonitoringGapRow(startMs = 50L, cause = GapCause.BRIDGE_DOWN, simId = null)

        newWriter().gapOpened(SimSlot(0), tsMs = 500L, cause = GapCause.NO_SERVICE)

        assertThat(health.closedAt.keys).containsExactly(2L)
        assertThat(health.openGaps().map { it.id }).containsExactly(1L, 3L)
    }
}
