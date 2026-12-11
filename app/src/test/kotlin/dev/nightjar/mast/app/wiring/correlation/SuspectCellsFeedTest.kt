package dev.nightjar.mast.app.wiring.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import org.junit.Test

// Synthetic test data only: test network 001-01, made-up cells.

@OptIn(ExperimentalCoroutinesApi::class)
class SuspectCellsFeedTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private fun cell(id: Long) = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = id)

    private fun incident(
        id: Long,
        type: IncidentType = IncidentType.UNTRUSTED_TOWER,
        sims: Set<SimSlot> = setOf(sim0),
        cells: List<CellKey> = listOf(cell(id)),
        open: Boolean = true,
        userVerdict: UserVerdict = UserVerdict.NONE,
    ) = Incident(
        id = IncidentId(id),
        type = type,
        verdict = Verdict.LIKELY_ATTACK,
        verdictBeforeGates = Verdict.LIKELY_ATTACK,
        sims = sims,
        cells = cells,
        startNs = 0L,
        endNs = 1_000L,
        startEpochMs = 1_000L,
        endEpochMs = 2_000L,
        open = open,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = userVerdict,
        reviewed = false,
    )

    private class FakeFeed : IncidentFeed {
        override val ready = MutableStateFlow(false)
        override val open = MutableStateFlow<List<Incident>>(emptyList())
        override val worstOpen24h: StateFlow<Verdict?> = MutableStateFlow(null)
        override fun changes(): Flow<IncidentUpdate> = emptyFlow()
    }

    @Test
    fun `only open tower incidents of the SIM give cells, newest first`() {
        val open = listOf(
            incident(1),
            incident(2, type = IncidentType.SERVICE_DROPPED),
            incident(3, open = false),
            incident(4, userVerdict = UserVerdict.FALSE_ALARM),
            incident(5, sims = setOf(sim1)),
            incident(6, sims = setOf(SimSlot.DEVICE)),
            incident(7, type = IncidentType.ENCRYPTION_OFF, cells = listOf(cell(7), cell(1))),
        )
        assertThat(SuspectCellsFeed.suspectCells(open, sim0)).containsExactly(cell(1), cell(7)).inOrder()
        assertThat(SuspectCellsFeed.suspectCells(open, sim1)).containsExactly(cell(5))
        assertThat(SuspectCellsFeed.suspectCells(emptyList(), sim0)).isEmpty()
    }

    @Test
    fun `the cells are bounded`() {
        val open = (1L..50L).map { incident(it) }
        assertThat(SuspectCellsFeed.suspectCells(open, sim0)).hasSize(SimContext.MAX_SUSPECT_CELLS)
    }

    @Test
    fun `the cells are unknown until the feed is ready, then follow the open list`() = runTest {
        val records = ContextRecords(listOf(sim0, sim1))
        val source = FakeFeed()
        SuspectCellsFeed(records = { records }, feed = { source }, resume = ResumeSignal()).start(backgroundScope)
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isNull()

        source.open.value = listOf(incident(1))
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isNull()

        source.ready.value = true
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).containsExactly(cell(1))
        assertThat(records.simContext(sim1, 0L)!!.suspectCells).isEmpty()

        source.open.value = emptyList()
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isEmpty()
    }

    @Test
    fun `stop sets the cells back to unknown and stops following, and a new start follows again`() = runTest {
        val records = ContextRecords(listOf(sim0))
        val source = FakeFeed().apply {
            ready.value = true
            open.value = listOf(incident(1))
        }
        val feed = SuspectCellsFeed(records = { records }, feed = { source }, resume = ResumeSignal())
        feed.start(backgroundScope)
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).containsExactly(cell(1))

        feed.stop()
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isNull()
        source.open.value = listOf(incident(2))
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isNull()

        feed.start(backgroundScope)
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).containsExactly(cell(2))
        feed.stop()
        feed.stop()
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isNull()
    }

    @Test
    fun `a second start while running does nothing and the end of the scope resets the cells`() = runTest {
        val records = ContextRecords(listOf(sim0))
        val source = FakeFeed().apply {
            ready.value = true
            open.value = listOf(incident(1))
        }
        val feed = SuspectCellsFeed(records = { records }, feed = { source }, resume = ResumeSignal())
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        feed.start(scope)
        feed.start(scope)
        runCurrent()
        assertThat(scope.coroutineContext[Job]!!.children.count()).isEqualTo(1)
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).containsExactly(cell(1))

        scope.cancel()
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isNull()
    }

    @Test
    fun `a failing feed leaves the cells unknown`() = runTest {
        val records = ContextRecords(listOf(sim0))
        SuspectCellsFeed(records = { records }, feed = { error("no feed") }, resume = ResumeSignal()).start(backgroundScope)
        runCurrent()
        assertThat(records.simContext(sim0, 0L)!!.suspectCells).isNull()
    }

    @Test
    fun `a feed that ended is followed again only at the next resume event`() = runTest {
        val records = ContextRecords(listOf(sim0))
        var feeds = 0
        val source = FakeFeed().apply { ready.value = true }
        val resume = ResumeSignal()
        SuspectCellsFeed(records = { records }, feed = { feeds++; error("no feed") }, resume = resume).start(backgroundScope)
        runCurrent()
        assertThat(feeds).isEqualTo(1)
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(feeds).isEqualTo(1)

        resume.fire()
        runCurrent()
        assertThat(feeds).isEqualTo(2)
        assertThat(source.ready.value).isTrue()
    }
}
