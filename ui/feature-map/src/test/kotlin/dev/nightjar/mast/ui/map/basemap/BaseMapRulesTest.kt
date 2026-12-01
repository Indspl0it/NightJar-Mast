package dev.nightjar.mast.ui.map.basemap

import app.cash.turbine.test
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class BaseMapRulesTest {

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val old = OfflineArea(1, south = 10.0, west = 20.0, north = 11.0, east = 21.0, zooms = 8..14)
    private val new = OfflineArea(2, south = 10.5, west = 20.5, north = 12.0, east = 22.0, zooms = 10..14)

    @Test
    fun mapLibreIsOneZoomLower() {
        assertEquals(14.0, BaseMapRules.mapLibreZoom(15), 0.0)
        assertEquals(0.0, BaseMapRules.mapLibreZoom(0), 0.0)
    }

    @Test
    fun theNewestAreaUnderThePointCovers() {
        assertEquals(2L, BaseMapRules.covering(listOf(old, new), 10.7, 20.7, zoom = 15)?.id)
        assertEquals(1L, BaseMapRules.covering(listOf(old, new), 10.2, 20.2, zoom = 15)?.id)
        assertNull(BaseMapRules.covering(listOf(old, new), 30.0, 20.2, zoom = 15))
    }

    @Test
    fun belowTheLowestStoredZoomNothingCovers() {
        // Screen zoom 10 is MapLibre zoom 9: below the lowest zoom of the newer area only.
        assertEquals(1L, BaseMapRules.covering(listOf(old, new), 10.7, 20.7, zoom = 10)?.id)
        assertNull(BaseMapRules.covering(listOf(old, new), 10.7, 20.7, zoom = 5))
        // Above the highest stored zoom MapLibre scales the tiles up.
        assertEquals(2L, BaseMapRules.covering(listOf(old, new), 10.7, 20.7, zoom = 18)?.id)
    }

    @Test
    fun themedReplacesTokensWithRgb() {
        val style = """{"paint":{"fill-color":"@water","line-color":"@other"}}"""
        val out = BaseMapRules.themed(style, mapOf("water" to 0xFF0A1B2C.toInt()))
        assertEquals("""{"paint":{"fill-color":"#0a1b2c","line-color":"@other"}}""", out)
    }

    private class FakeSource(initial: OfflineBaseMap?) : OfflineBaseMapSource {
        val state = MutableStateFlow(initial)
        val used = mutableListOf<Long>()
        override val baseMap: Flow<OfflineBaseMap?> get() = state
        override suspend fun markUsed(id: Long) {
            used += id
        }
    }

    @Test
    fun theViewModelGivesTheBaseMapAndMarksEachAreaOnce() = runTest {
        val map = OfflineBaseMap("{}", listOf(old))
        val source = FakeSource(null)
        val vm = BaseMapViewModel(source)
        vm.uiState.test {
            assertEquals(BaseMapUiState.None, awaitItem())
            source.state.value = map
            assertEquals(BaseMapUiState.Ready(map), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        vm.onAreaShown(1)
        vm.onAreaShown(1)
        assertEquals(listOf(1L), source.used)
    }

    @Test
    fun withoutASourceThereIsNoBaseMap() = runTest {
        val vm = BaseMapViewModel(null)
        vm.uiState.test {
            assertEquals(BaseMapUiState.None, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        vm.onAreaShown(1)
    }
}
