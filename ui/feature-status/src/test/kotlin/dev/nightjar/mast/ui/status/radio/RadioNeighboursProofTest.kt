package dev.nightjar.mast.ui.status.radio

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.NeighbourCell
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.ui.status.radio.vm.RadioModel
import dev.nightjar.mast.ui.status.radio.vm.RadioUiState
import dev.nightjar.mast.ui.status.radio.vm.RadioViewModel
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import dev.nightjar.mast.ui.status.vm.TestRadioFeed
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.NetType

/** The "Neighbour towers" section shows only when the neighbour list is proven. */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioNeighboursProofTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val serving = CellSample(
        tsMs = StatusFixtures.NOW_MS,
        sim = StatusFixtures.SIM_1,
        netType = NetType.NET_TYPE_LTE,
        band = "B3",
        arfcn = 1_300,
        pci = 112,
        rsrp = -92.0,
        screenOn = true,
    )

    private fun live(neighbours: List<NeighbourCell>) = RadioLive(
        sim = StatusFixtures.SIM_1,
        carrierName = "Test",
        serving = serving,
        neighbours = neighbours,
        updatedMs = StatusFixtures.NOW_MS,
    )

    private suspend fun modelOf(value: RadioLive, capability: Flow<Boolean>): RadioModel {
        val feed = TestRadioFeed(mapOf(StatusFixtures.SIM_1 to value), emptyList())
        val vm = RadioViewModel(
            feed = feed,
            neighboursProven = false,
            clock = { StatusFixtures.NOW_MS },
            neighbourCapability = capability,
        )
        var model: RadioModel? = null
        vm.uiState.test {
            vm.show(StatusFixtures.SIM_1.index)
            var state = awaitItem()
            while (state !is RadioUiState.Live) state = awaitItem()
            // The capability starts as "not known" so a slow registry never blocks the screen; the
            // settled state is the newest one once the capability value has come.
            val newest = cancelAndConsumeRemainingEvents()
                .mapNotNull { ((it as? app.cash.turbine.Event.Item)?.value as? RadioUiState.Live)?.radio }
                .lastOrNull()
            model = newest ?: state.radio
        }
        return checkNotNull(model)
    }

    @Test
    fun realNeighbourDataShowsTheSection() = runTest {
        val model = modelOf(live(listOf(NeighbourCell(NetType.NET_TYPE_LTE, band = "B3", pci = 7, rsrp = -101.0))), flowOf(false))
        assertEquals(listOf(-101), model.neighbours?.map { it.dbm })
    }

    @Test
    fun anAvailableCapabilityShowsAnEmptyList() = runTest {
        val model = modelOf(live(emptyList()), flowOf(true))
        assertEquals(emptyList(), model.neighbours)
    }

    @Test
    fun noDataAndNoCapabilityHideTheSection() = runTest {
        val model = modelOf(live(emptyList()), flowOf(false))
        assertNull(model.neighbours)
    }
}
