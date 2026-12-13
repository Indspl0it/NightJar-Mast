package dev.nightjar.mast.ui.status.radio

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.ComponentCarrier
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SimServices
import dev.nightjar.mast.core.api.read.SourceState
import java.time.LocalDate
import kotlinx.coroutines.flow.flowOf
import dev.nightjar.mast.core.api.read.NeighbourCell
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.status.radio.vm.IdentifierKind
import dev.nightjar.mast.ui.status.radio.vm.RadioRules
import dev.nightjar.mast.ui.status.radio.vm.RadioUiState
import dev.nightjar.mast.ui.status.radio.vm.RadioViewModel
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import dev.nightjar.mast.ui.status.vm.TestRadioFeed
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.NetType

@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelTest {

    private val window = TimeSpan(StatusFixtures.NOW_MS - HOUR_MS, StatusFixtures.NOW_MS)

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun serving(netType: NetType, ta: Int? = null) = CellSample(
        tsMs = StatusFixtures.NOW_MS,
        sim = StatusFixtures.SIM_1,
        netType = netType,
        band = "n78",
        arfcn = 627_264,
        pci = 112,
        rsrp = -92.0,
        rsrq = -11.0,
        sinr = 13.0,
        ta = ta,
        screenOn = true,
    )

    private fun live(serving: CellSample?, carriers: List<ComponentCarrier> = emptyList()) = RadioLive(
        sim = StatusFixtures.SIM_1,
        carrierName = "Airtel",
        serving = serving,
        encrypted = true,
        carriers = carriers,
        neighbours = listOf(NeighbourCell(NetType.NET_TYPE_LTE, band = "B3", pci = 7, rsrp = -101.0)),
        updatedMs = StatusFixtures.NOW_MS,
    )

    @Test
    fun distanceIsNeverMeasuredOn5G() {
        val model = RadioRules.model(live(serving(NetType.NET_TYPE_NR_NSA, ta = 3)), emptyList(), window, false)
        assertEquals(ChartNetworkType.FiveG, model.netType)
        assertTrue(model.distance.notMeasuredOn5G)
        assertNull(model.distance.metres)
    }

    @Test
    fun distanceOn4GComesFromTheTimingAdvance() {
        val model = RadioRules.model(live(serving(NetType.NET_TYPE_LTE, ta = 2)), emptyList(), window, false)
        assertEquals(156, model.distance.metres)
    }

    @Test
    fun missingBandwidthStaysNotReported() {
        val carriers = listOf(
            ComponentCarrier(NetType.NET_TYPE_NR_NSA, band = "n78", bandwidthKhz = 100_000, primary = true),
            ComponentCarrier(NetType.NET_TYPE_LTE, band = "B3", bandwidthKhz = null),
        )
        val model = RadioRules.model(live(serving(NetType.NET_TYPE_NR_NSA), carriers), emptyList(), window, false)
        assertEquals(listOf(100, null), model.carriers.map { it.bandwidthMhz })
    }

    @Test
    fun neighboursStayHiddenUntilProven() {
        val hidden = RadioRules.model(live(serving(NetType.NET_TYPE_NR_NSA)), emptyList(), window, false)
        assertNull(hidden.neighbours)
        val shown = RadioRules.model(live(serving(NetType.NET_TYPE_NR_NSA)), emptyList(), window, true)
        assertEquals(listOf(-101), shown.neighbours?.map { it.dbm })
    }

    @Test
    fun anUnknownCellIsNeverTrusted() {
        val model = RadioRules.model(live(serving(NetType.NET_TYPE_NR_NSA)), emptyList(), window, false)
        assertNull(model.tower.state)
        val arfcn = model.identifiers.first { it.first == IdentifierKind.ARFCN }
        assertEquals(IdentifierKind.ARFCN to "627264 (n78)", arfcn)
    }

    @Test
    fun theRsrpIdentifierIsANumberWithoutAHardCodedUnit() {
        val model = RadioRules.model(live(serving(NetType.NET_TYPE_LTE)), emptyList(), window, false)
        assertEquals(IdentifierKind.RSRP to "-92", model.identifiers.first { it.first == IdentifierKind.RSRP })
    }

    @Test
    fun theHistoryHoldsOneValuePerMinuteForTheWholeHour() {
        val start = window.endMs - 60 * MINUTE_MS
        val a = serving(NetType.NET_TYPE_NR_NSA).copy(tsMs = start + 10_000, rsrp = -90.0, cellKey = null)
        val history = listOf(
            a,
            a.copy(tsMs = start + 20_000, rsrp = -100.0),
            a.copy(tsMs = start + 5 * MINUTE_MS + 1_000, netType = NetType.NET_TYPE_GSM),
        )
        val minutes = RadioRules.minutes(history, window)
        assertEquals(60, minutes.rsrp.size)
        assertEquals(-95, minutes.rsrp[0], "the mean of the samples of the minute")
        assertEquals(-100, minutes.rsrp[1], "a minute with no report holds the last report")
        assertEquals(ChartNetworkType.FiveG, minutes.networks[4])
        assertEquals(ChartNetworkType.TwoG, minutes.networks[5])
        assertEquals(ChartNetworkType.TwoG, minutes.networks[59], "the last report holds to the end of the hour")
        assertTrue(minutes.hasData)
        assertTrue(minutes.cellChanges.isEmpty())
    }

    @Test
    fun aQuietScreenOffTimeHoldsTheLastReportAndOnlyAGapIsEmpty() {
        val start = window.endMs - 60 * MINUTE_MS
        val a = serving(NetType.NET_TYPE_LTE).copy(tsMs = start + 2 * MINUTE_MS + 5_000, rsrp = -90.0, cellKey = CELL_A)
        val b = a.copy(tsMs = start + 40 * MINUTE_MS + 5_000, rsrp = -110.0, cellKey = CELL_B)
        // The SIM had no service from minute 20 to minute 30.
        val gap = TimeSpan(start + 20 * MINUTE_MS + 1_000, start + 30 * MINUTE_MS)
        val minutes = RadioRules.minutes(listOf(a, b), window, before = null, gaps = listOf(gap))
        assertNull(minutes.rsrp[0], "no report before the first one")
        assertNull(minutes.rsrp[1])
        assertEquals(-90, minutes.rsrp[2])
        assertEquals(-90, minutes.rsrp[19], "no report for 17 minutes: the value holds")
        assertEquals(-90, minutes.rsrp[20], "the value held at the start of the minute of the gap")
        assertNull(minutes.rsrp[21], "no service")
        assertNull(minutes.rsrp[39], "after the gap nothing holds until the next report")
        assertEquals(-110, minutes.rsrp[40])
        assertEquals(-110, minutes.rsrp[59])
        assertEquals(listOf(40), minutes.cellChanges)
    }

    @Test
    fun theReportBeforeTheHourHoldsIntoIt() {
        val start = window.endMs - 60 * MINUTE_MS
        val before = serving(NetType.NET_TYPE_LTE).copy(tsMs = start - 30 * MINUTE_MS, rsrp = -101.0, cellKey = CELL_A)
        val next = before.copy(tsMs = start + 10 * MINUTE_MS, rsrp = -95.0, cellKey = CELL_B)
        val minutes = RadioRules.minutes(listOf(next), window, before = before)
        assertEquals(-101, minutes.rsrp[0])
        assertEquals(-101, minutes.rsrp[9])
        assertEquals(-95, minutes.rsrp[10])
        assertEquals(listOf(10), minutes.cellChanges, "the change from the tower before the hour is marked")
        // A gap between that report and the hour ends its hold.
        val gap = TimeSpan(start - 20 * MINUTE_MS, start - 10 * MINUTE_MS)
        val cut = RadioRules.minutes(listOf(next), window, before = before, gaps = listOf(gap))
        assertNull(cut.rsrp[0])
        assertNull(cut.rsrp[9])
        assertEquals(-95, cut.rsrp[10])
    }

    @Test
    fun samplesOutsideTheWindowAreIgnored() {
        val old = serving(NetType.NET_TYPE_LTE).copy(tsMs = window.startMs - 5 * MINUTE_MS)
        val minutes = RadioRules.minutes(listOf(old), window)
        assertTrue(!minutes.hasData)
    }

    @Test
    fun qualityIsClamped() {
        assertEquals(0f, RadioRules.quality(-300.0))
        assertEquals(1f, RadioRules.quality(-10.0))
        assertNull(RadioRules.quality(null))
        assertNull(RadioRules.quality(Double.NaN))
    }

    @Test
    fun withoutASourceTheScreenSaysUnavailable() = runTest {
        val vm = RadioViewModel(feed = null, neighboursProven = false, clock = { StatusFixtures.NOW_MS })
        vm.uiState.test {
            assertEquals(RadioUiState.Loading, awaitItem())
            vm.show(1)
            assertEquals(RadioUiState.Unavailable(2), awaitItem())
        }
    }

    @Test
    fun liveValuesReachTheScreen() = runTest {
        val feed = TestRadioFeed(
            mapOf(StatusFixtures.SIM_1 to live(serving(NetType.NET_TYPE_NR_NSA))),
            StatusFixtures.samples(StatusFixtures.SIM_1),
        )
        val vm = RadioViewModel(feed = feed, neighboursProven = false, clock = { StatusFixtures.NOW_MS })
        vm.uiState.test {
            assertEquals(RadioUiState.Loading, awaitItem())
            vm.show(StatusFixtures.SIM_1.index)
            var state = awaitItem()
            while (state !is RadioUiState.Live || !state.radio.history.hasData) state = awaitItem()
            assertEquals("Airtel", state.radio.carrier)
            assertEquals(1, state.radio.simNumber)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theNeighbourCountOfTheCellReportShowsWhenTheListIsEmpty() {
        val counted = live(serving(NetType.NET_TYPE_NR_SA)).copy(neighbours = emptyList(), neighbourCount = 3)
        val shown = RadioRules.model(counted, emptyList(), window, true)
        assertEquals(emptyList(), shown.neighbours)
        assertEquals(3, shown.neighbourCount)
        // The count is never below the listed neighbours.
        assertEquals(1, RadioRules.model(live(serving(NetType.NET_TYPE_NR_SA)).copy(neighbourCount = 0), emptyList(), window, true).neighbourCount)
        assertNull(RadioRules.model(counted, emptyList(), window, false).neighbourCount)
    }

    @Test
    fun aCellReportWithACountProvesNeighboursOnThePhone() = runTest {
        val feed = TestRadioFeed(
            mapOf(StatusFixtures.SIM_1 to live(serving(NetType.NET_TYPE_NR_SA)).copy(neighbours = emptyList(), neighbourCount = 0)),
            StatusFixtures.samples(StatusFixtures.SIM_1),
        )
        val vm = RadioViewModel(feed = feed, neighboursProven = false, clock = { StatusFixtures.NOW_MS })
        vm.uiState.test {
            assertEquals(RadioUiState.Loading, awaitItem())
            vm.show(StatusFixtures.SIM_1.index)
            var state = awaitItem()
            while (state !is RadioUiState.Live) state = awaitItem()
            assertEquals(emptyList(), state.radio.neighbours)
            assertEquals(0, state.radio.neighbourCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theModemLogStateReachesTheSimDetail() = runTest {
        val feed = TestRadioFeed(
            mapOf(StatusFixtures.SIM_1 to live(serving(NetType.NET_TYPE_NR_SA))),
            StatusFixtures.samples(StatusFixtures.SIM_1),
        )
        val vm = RadioViewModel(
            feed = feed,
            neighboursProven = false,
            clock = { StatusFixtures.NOW_MS },
            modemLogs = dev.nightjar.mast.ui.status.vm.StatusModemLogsSource { kotlinx.coroutines.flow.flowOf(true) },
        )
        vm.uiState.test {
            assertEquals(RadioUiState.Loading, awaitItem())
            vm.show(StatusFixtures.SIM_1.index)
            var state = awaitItem()
            while (state !is RadioUiState.Live || !state.radio.modemLogsEncrypted) state = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anOpenScreenWithNoNewReportShowsStaleAtTheNextTick() = runTest {
        val feed = TestRadioFeed(
            mapOf(StatusFixtures.SIM_1 to live(serving(NetType.NET_TYPE_NR_NSA))),
            StatusFixtures.samples(StatusFixtures.SIM_1),
        )
        var now = StatusFixtures.NOW_MS
        val tick = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val vm = RadioViewModel(
            feed = feed,
            neighboursProven = false,
            clock = { now },
            staleTick = tick,
        )
        vm.uiState.test {
            assertEquals(RadioUiState.Loading, awaitItem())
            vm.show(StatusFixtures.SIM_1.index)
            var state = awaitItem()
            while (state !is RadioUiState.Live || !state.radio.history.hasData) state = awaitItem()
            assertEquals(false, state.radio.stale)

            // No new report comes. Three minutes pass and the tick of the open screen fires.
            now += 3 * 60_000L
            tick.emit(Unit)
            var later = awaitItem()
            while (later !is RadioUiState.Live || !later.radio.stale) later = awaitItem()
            assertTrue(later.radio.stale)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun emptySlotShowsNoSim() = runTest {
        val feed = TestRadioFeed(emptyMap(), emptyList())
        val vm = RadioViewModel(feed = feed, neighboursProven = false, clock = { StatusFixtures.NOW_MS })
        vm.uiState.test {
            assertEquals(RadioUiState.Loading, awaitItem())
            vm.show(1)
            assertIs<RadioUiState.NoSim>(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFailedLiveFeedSaysNoDataNotNoSim() = runTest {
        val broken = object : RadioLiveFeed by TestRadioFeed(emptyMap(), emptyList()) {
            override fun live(sim: SimSlot): Flow<RadioLive> = flow { throw IllegalStateException("bridge dropped") }
        }
        val vm = RadioViewModel(feed = broken, neighboursProven = false, clock = { StatusFixtures.NOW_MS })
        vm.uiState.test {
            assertEquals(RadioUiState.Loading, awaitItem())
            vm.show(1)
            assertEquals(RadioUiState.NoData(2), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun healthOf(vararg services: SimServices) = object : HealthFeed {
        override fun health(): Flow<HealthStatus> = flowOf(
            HealthStatus(
                monitoring = MonitoringState.LIVE,
                bridge = SourceState.LIVE,
                modemData = SourceState.LIVE,
                simServices = services.toList(),
                updatedMs = StatusFixtures.NOW_MS,
            ),
        )

        override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> = flow { }
    }

    private suspend fun servicesFor(health: HealthFeed?, slot: Int, expectServices: Boolean = true): SimServices? {
        val feed = TestRadioFeed(
            mapOf(StatusFixtures.SIM_1 to live(serving(NetType.NET_TYPE_NR_NSA))),
            StatusFixtures.samples(StatusFixtures.SIM_1),
        )
        val vm = RadioViewModel(feed = feed, neighboursProven = false, clock = { StatusFixtures.NOW_MS }, health = health)
        var result: SimServices? = null
        vm.uiState.test {
            awaitItem()
            vm.show(slot)
            var state = awaitItem()
            while (state !is RadioUiState.Live || !state.radio.history.hasData) state = awaitItem()
            result = state.radio.services
            // The services arrive with the health value; wait for it when it exists.
            if (health != null && expectServices && result == null) {
                var next = awaitItem()
                while (next !is RadioUiState.Live || next.radio.services == null) next = awaitItem()
                result = next.radio.services
            }
            cancelAndIgnoreRemainingEvents()
        }
        return result
    }

    @Test
    fun theSimServicesOfThisSimReachTheScreen() = runTest {
        val mine = SimServices(StatusFixtures.SIM_1, callForwarding = true, simAppsChanged = false, voicemailChanged = null)
        val other = SimServices(SimSlot(1), callForwarding = false)
        assertEquals(mine, servicesFor(healthOf(other, mine), StatusFixtures.SIM_1.index))
    }

    @Test
    fun withoutAHealthFeedTheServicesAreNotShown() = runTest {
        assertNull(servicesFor(null, StatusFixtures.SIM_1.index))
    }

    @Test
    fun aFailingHealthFeedDoesNotHideTheRadio() = runTest {
        val broken = object : HealthFeed {
            override fun health(): Flow<HealthStatus> = flow { throw IllegalStateException("feed down") }
            override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> = flow { }
        }
        // A failed feed never gives a value, so the test does not wait for one.
        assertNull(servicesFor(broken, StatusFixtures.SIM_1.index, expectServices = false))
    }

    private companion object {
        const val HOUR_MS = 60L * 60 * 1000
        const val MINUTE_MS = 60_000L
        val CELL_A: String = CellKeys.global("lte", "001", "01", 100L, 1_001L)
        val CELL_B: String = CellKeys.global("lte", "001", "01", 100L, 1_002L)
    }
}
