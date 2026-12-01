package dev.nightjar.mast.recorder.sampler.serving

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.runtime.ScreenStateSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServingCellSamplerTest {

    private class TestClock(private val scope: TestScope) : Clock {
        override fun elapsedNs(): Long = scope.testScheduler.currentTime * 1_000_000L
        override fun wallMs(): Long = 1_700_000_000_000L + scope.testScheduler.currentTime
    }

    private class Screen(on: Boolean) : ScreenStateSource {
        val flow = MutableStateFlow(on)
        override val screenOn: StateFlow<Boolean> = flow
    }

    private class Writer : ServingSampleWriter {
        val samples = mutableListOf<CellSample>()
        val changes = mutableListOf<ServingCellChange>()
        var failChanges = false
        val gaps = mutableListOf<String>()

        override fun offer(sample: CellSample): Boolean {
            samples += sample
            return true
        }

        override suspend fun gapOpened(sim: SimSlot, tsMs: Long, cause: String) {
            gaps += "open ${sim.index} $cause"
        }

        override suspend fun gapClosed(sim: SimSlot, tsMs: Long) {
            gaps += "close ${sim.index}"
        }

        override suspend fun cellChanged(change: ServingCellChange) {
            if (failChanges) throw IllegalStateException("store closed")
            changes += change
        }
    }

    private var seq = 0L

    private fun envelope(sim: Int, wallMs: Long) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = 0L,
        ts_wall_ms = wallMs,
        sim = sim,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
    )

    private fun cell(
        sim: Int = 0,
        cellId: Long = 256L,
        registered: Boolean = true,
        rsrp: Int = -95,
        wallMs: Long = 0L,
    ) = envelope(sim, wallMs).copy(
        cell_observed = CellObserved(
            cell = CellKey(
                net_type = NetType.NET_TYPE_LTE,
                mcc = "001",
                mnc = "01",
                tac_or_lac = 4660,
                cell_id = cellId,
                pci = 17,
                arfcn = 1300,
                band = "B3",
            ),
            serving = true,
            registered = registered,
            rsrp = rsrp,
            rsrq = -11,
            sinr = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
        ),
    )

    private fun registration(sim: Int, state: RegistrationState.State) =
        envelope(sim, 0L).copy(registration_state = RegistrationState(state = state))

    private class Setup(val bus: FakeEventBus, val screen: Screen, val writer: Writer, val sampler: ServingCellSampler)

    private fun TestScope.setup(screenOn: Boolean = true): Setup {
        val bus = FakeEventBus()
        val screen = Screen(screenOn)
        val writer = Writer()
        val sampler = ServingCellSampler(bus, screen, writer, TestClock(this))
        backgroundScope.launch { sampler.run() }
        runCurrent()
        return Setup(bus, screen, writer, sampler)
    }

    @Test
    fun eachSignalChangeWritesOneRowWithTheEventTime() = runTest {
        val s = setup()

        s.bus.publish(listOf(cell(rsrp = -95, wallMs = 1_000L), cell(rsrp = -97, wallMs = 3_500L)))
        runCurrent()

        assertThat(s.writer.samples.map { it.tsMs }).containsExactly(1_000L, 3_500L).inOrder()
        val first = s.writer.samples.first()
        assertThat(first.sim).isEqualTo(SimSlot(0))
        assertThat(first.rsrp).isEqualTo(-95.0)
        assertThat(first.rsrq).isEqualTo(-11.0)
        assertThat(first.sinr).isNull()
        assertThat(first.tac).isEqualTo(4660L)
        assertThat(first.nrState).isEqualTo("none")
        assertThat(first.screenOn).isTrue()
        assertThat(s.sampler.written).isEqualTo(2L)
    }

    @Test
    fun lostServiceWritesAGapAndTheNextSampleClosesIt() = runTest {
        val s = setup()
        s.bus.publish(listOf(cell(wallMs = 1_000L)))
        runCurrent()
        // The first sample closes the gaps that an earlier run can have left open.
        assertThat(s.writer.gaps).containsExactly("close 0")

        s.bus.publish(listOf(registration(0, RegistrationState.State.STATE_NO_SERVICE)))
        runCurrent()
        assertThat(s.writer.gaps).containsExactly("close 0", "open 0 no_service").inOrder()

        // A second loss report does not open a second gap.
        s.bus.publish(listOf(registration(0, RegistrationState.State.STATE_NO_SERVICE)))
        runCurrent()
        assertThat(s.writer.gaps).hasSize(2)

        s.bus.publish(
            listOf(registration(0, RegistrationState.State.STATE_REGISTERED_HOME), cell(rsrp = -80, wallMs = 9_000L)),
        )
        runCurrent()
        assertThat(s.writer.gaps).containsExactly("close 0", "open 0 no_service", "close 0").inOrder()
    }

    @Test
    fun stoppingTheSamplerWritesAMonitoringOffGapForEachSampledSim() = runTest {
        val bus = FakeEventBus()
        val writer = Writer()
        val job = backgroundScope.launch { ServingCellSampler(bus, Screen(true), writer, TestClock(this@runTest)).run() }
        runCurrent()
        bus.publish(listOf(cell(sim = 0, wallMs = 1_000L), cell(sim = 1, wallMs = 1_000L)))
        runCurrent()

        job.cancel()
        runCurrent()

        assertThat(writer.gaps).containsAtLeast("open 0 monitoring_off", "open 1 monitoring_off")
    }

    @Test
    fun nothingIsWrittenWhileNoEventComes() = runTest {
        val s = setup()
        s.bus.publish(listOf(cell(wallMs = 1_000L)))
        runCurrent()
        val before = s.writer.samples.size

        // An hour with the screen on, then the screen off, then another hour: no event, no row.
        advanceTimeBy(60 * 60_000L)
        s.screen.flow.value = false
        advanceTimeBy(60 * 60_000L)

        assertThat(before).isEqualTo(1)
        assertThat(s.writer.samples).hasSize(1)
    }

    @Test
    fun aReportThatRepeatsTheLastRowWritesNothing() = runTest {
        val s = setup()

        s.bus.publish(listOf(cell(wallMs = 1_000L), cell(wallMs = 2_000L), cell(wallMs = 3_000L, rsrp = -90)))
        runCurrent()

        assertThat(s.writer.samples.map { it.tsMs }).containsExactly(1_000L, 3_000L).inOrder()
    }

    @Test
    fun theScreenStateIsNotAReasonForARowButIsStoredWithTheNextRow() = runTest {
        val s = setup(screenOn = true)
        s.bus.publish(listOf(cell(wallMs = 1_000L)))
        runCurrent()

        s.screen.flow.value = false
        s.bus.publish(listOf(cell(wallMs = 2_000L)))
        runCurrent()
        s.bus.publish(listOf(cell(wallMs = 3_000L, rsrp = -80)))
        runCurrent()

        assertThat(s.writer.samples.map { it.screenOn }).containsExactly(true, false).inOrder()
    }

    @Test
    fun anUnregisteredSimIsNotSampled() = runTest {
        val s = setup()
        s.bus.publish(listOf(registration(0, RegistrationState.State.STATE_NO_SERVICE)))

        s.bus.publish(listOf(cell(wallMs = 1_000L), cell(wallMs = 2_000L, rsrp = -70)))
        runCurrent()

        assertThat(s.writer.samples).isEmpty()
    }

    @Test
    fun aRegistrationEventSwitchesSamplingOnAndOffWithoutAFollowUpTimer() = runTest {
        val s = setup()
        s.bus.publish(listOf(registration(0, RegistrationState.State.STATE_REGISTERED_HOME)))
        s.bus.publish(listOf(cell(wallMs = 1_000L)))
        runCurrent()
        s.bus.publish(listOf(registration(0, RegistrationState.State.STATE_NO_SERVICE)))
        s.bus.publish(listOf(cell(wallMs = 2_000L, rsrp = -80)))
        runCurrent()

        assertThat(s.writer.samples.map { it.tsMs }).containsExactly(1_000L)
    }

    @Test
    fun aReportOnlyMarkedRegisteredCountsWithoutARegistrationEvent() = runTest {
        val s = setup()
        s.bus.publish(listOf(cell(registered = false, wallMs = 1_000L)))
        runCurrent()
        assertThat(s.writer.samples).isEmpty()

        s.bus.publish(listOf(cell(registered = true, wallMs = 2_000L)))
        runCurrent()
        assertThat(s.writer.samples).hasSize(1)
    }

    @Test
    fun aNeighbourCellReportWritesNoRow() = runTest {
        val s = setup()
        val neighbour = cell(wallMs = 1_000L)
        s.bus.publish(listOf(neighbour.copy(cell_observed = neighbour.cell_observed!!.copy(serving = false))))
        runCurrent()

        assertThat(s.writer.samples).isEmpty()
        assertThat(s.writer.changes).isEmpty()
    }

    @Test
    fun eachSimHasItsOwnRows() = runTest {
        val s = setup()

        s.bus.publish(listOf(cell(sim = 0, wallMs = 1_000L), cell(sim = 1, wallMs = 1_000L)))
        runCurrent()

        assertThat(s.writer.samples.map { it.sim }).containsExactly(SimSlot(0), SimSlot(1))
    }

    @Test
    fun aCellChangeIsWrittenOnceToTheCellHistory() = runTest {
        val s = setup()
        s.bus.publish(listOf(cell(cellId = 256L), cell(cellId = 256L), cell(cellId = 512L)))
        runCurrent()

        assertThat(s.writer.changes.map { it.cid }).containsExactly(256L, 512L).inOrder()
        val change = s.writer.changes.first()
        assertThat(change.netType).isEqualTo("lte")
        assertThat(change.mcc).isEqualTo(1)
        assertThat(change.mnc).isEqualTo(1)
        assertThat(change.area).isEqualTo(4660L)
        assertThat(change.rsrp).isEqualTo(-95.0)
        assertThat(change.tsMs).isGreaterThan(0L)
    }

    @Test
    fun aCellHistoryFailureIsCountedAndSamplingGoesOn() = runTest {
        val s = setup()
        s.writer.failChanges = true

        s.bus.publish(listOf(cell(wallMs = 1_000L), cell(wallMs = 2_000L, rsrp = -70)))
        runCurrent()

        assertThat(s.sampler.historyFailures).isAtLeast(1L)
        assertThat(s.writer.samples).hasSize(2)
    }

    @Test
    fun aCellChangeThatFailedIsWrittenAgainWithTheNextReport() = runTest {
        val s = setup()
        s.writer.failChanges = true
        s.bus.publish(listOf(cell(cellId = 256L)))
        runCurrent()
        assertThat(s.writer.changes).isEmpty()

        s.writer.failChanges = false
        s.bus.publish(listOf(cell(cellId = 256L), cell(cellId = 256L)))
        runCurrent()

        assertThat(s.writer.changes.map { it.cid }).containsExactly(256L)
    }
}
