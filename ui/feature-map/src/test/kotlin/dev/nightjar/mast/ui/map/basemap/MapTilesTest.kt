package dev.nightjar.mast.ui.map.basemap

import app.cash.turbine.test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MapTilesTest {

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class FakePort(var answer: () -> MapTilesPlan = { MapTilesPlan.QUEUED }) : MapTilesPort {
        val running = MutableStateFlow(false)
        override val downloading: Flow<Boolean> = running
        val noSource = MutableStateFlow(false)
        override val sourceUnavailable: Flow<Boolean> = noSource
        val failed = MutableStateFlow(false)
        override val fileFailed: Flow<Boolean> = failed
        val fixes = mutableListOf<Triple<Double, Double, Double?>>()

        override suspend fun planAroundFix(latitude: Double, longitude: Double, accuracyMetres: Double?): MapTilesPlan {
            fixes += Triple(latitude, longitude, accuracyMetres)
            return answer()
        }
    }

    private class FakeNetwork(initial: Boolean = true) : NetworkStatus {
        val state = MutableStateFlow(initial)
        override val online: Flow<Boolean> = state
    }

    @Test
    fun aRunningDownloadComesFirstThenNoConnectionThenNotDownloaded() {
        assertEquals(EmptyAreaReason.DOWNLOAD_RUNNING, EmptyAreaRules.reason(true, online = true, serverNotSet = false))
        assertEquals(EmptyAreaReason.DOWNLOAD_RUNNING, EmptyAreaRules.reason(true, online = false, serverNotSet = false))
        assertEquals(EmptyAreaReason.NO_CONNECTION, EmptyAreaRules.reason(false, online = false, serverNotSet = false))
        assertEquals(EmptyAreaReason.NOT_DOWNLOADED, EmptyAreaRules.reason(false, online = true, serverNotSet = false))
        assertEquals(EmptyAreaReason.SERVER_NOT_SET, EmptyAreaRules.reason(true, online = true, serverNotSet = true))
    }

    @Test
    fun theReasonFollowsTheDownloadAndTheConnection() = runTest {
        val port = FakePort()
        val network = FakeNetwork()
        val vm = MapTilesViewModel(port, network)

        vm.uiState.test {
            assertEquals(EmptyAreaReason.NOT_DOWNLOADED, awaitItem().reason)
            network.state.value = false
            assertEquals(EmptyAreaReason.NO_CONNECTION, awaitItem().reason)
            port.running.value = true
            assertEquals(EmptyAreaReason.DOWNLOAD_RUNNING, awaitItem().reason)
            port.running.value = false
            assertEquals(EmptyAreaReason.NO_CONNECTION, awaitItem().reason)
            network.state.value = true
            assertEquals(EmptyAreaReason.NOT_DOWNLOADED, awaitItem().reason)
        }
    }

    @Test
    fun aSourceWithoutTheMapShowsItsOwnReasonUntilTheNextRunChangesIt() = runTest {
        val port = FakePort()
        val vm = MapTilesViewModel(port, FakeNetwork())

        vm.uiState.test {
            assertEquals(EmptyAreaReason.NOT_DOWNLOADED, awaitItem().reason)
            port.noSource.value = true
            assertEquals(EmptyAreaReason.SOURCE_UNAVAILABLE, awaitItem().reason)
            port.noSource.value = false
            assertEquals(EmptyAreaReason.NOT_DOWNLOADED, awaitItem().reason)
        }
        assertEquals(
            EmptyAreaReason.SOURCE_UNAVAILABLE,
            EmptyAreaRules.reason(false, online = false, serverNotSet = false, sourceUnavailable = true),
        )
        assertEquals(
            EmptyAreaReason.SERVER_NOT_SET,
            EmptyAreaRules.reason(false, online = true, serverNotSet = true, sourceUnavailable = true),
        )
    }

    @Test
    fun aRegionFileThatFailedItsCheckShowsItsOwnReasonUntilItIsDownloadedAgain() = runTest {
        val port = FakePort()
        val vm = MapTilesViewModel(port, FakeNetwork(initial = false))

        vm.uiState.test {
            assertEquals(EmptyAreaReason.NO_CONNECTION, awaitItem().reason)
            port.failed.value = true
            assertEquals(EmptyAreaReason.FILE_FAILED_CHECK, awaitItem().reason)
            port.failed.value = false
            assertEquals(EmptyAreaReason.NO_CONNECTION, awaitItem().reason)
        }
        assertEquals(
            EmptyAreaReason.FILE_FAILED_CHECK,
            EmptyAreaRules.reason(true, online = true, serverNotSet = false, fileFailed = true),
        )
        assertEquals(
            EmptyAreaReason.SERVER_NOT_SET,
            EmptyAreaRules.reason(false, online = true, serverNotSet = true, fileFailed = true),
        )
    }

    @Test
    fun aMockPositionWithoutAccuracyIsPassedOnce() {
        val port = FakePort()
        val vm = MapTilesViewModel(port, FakeNetwork())

        vm.onPosition(-33.9, 151.2, null)
        vm.onPosition(-33.9001, 151.2001, null)

        assertEquals(listOf(Triple(-33.9, 151.2, null)), port.fixes)
    }

    @Test
    fun aNewCellAsksAgainAndAFailedAskIsNotRepeated() {
        val port = FakePort { error("no downloader") }
        val vm = MapTilesViewModel(port, FakeNetwork())

        vm.onPosition(10.0, 20.0, 5.0)
        vm.onPosition(10.0, 20.0, 5.0)
        assertEquals(1, port.fixes.size)

        vm.onPosition(10.5, 20.0, 5.0)
        assertEquals(2, port.fixes.size)
    }

    @Test
    fun aRegionHostThatIsNotSetShowsItsLineAndAPositionWithoutARegionShowsItsOwn() = runTest {
        val port = FakePort { MapTilesPlan.HOST_NOT_SET }
        val vm = MapTilesViewModel(port, FakeNetwork())

        vm.uiState.test {
            assertEquals(EmptyAreaReason.NOT_DOWNLOADED, awaitItem().reason)
            vm.onPosition(1.0, 2.0, 5.0)
            assertEquals(EmptyAreaReason.SERVER_NOT_SET, awaitItem().reason)
            port.answer = { MapTilesPlan.NO_REGION }
            vm.onPosition(5.0, 2.0, 5.0)
            assertEquals(EmptyAreaReason.NO_REGION, awaitItem().reason)
            port.answer = { MapTilesPlan.QUEUED }
            vm.onPosition(9.0, 2.0, 5.0)
            assertEquals(EmptyAreaReason.NOT_DOWNLOADED, awaitItem().reason)
        }
    }

    @Test
    fun aRunningDownloadComesBeforeTheNoRegionLine() {
        assertEquals(
            EmptyAreaReason.DOWNLOAD_RUNNING,
            EmptyAreaRules.reason(true, online = true, serverNotSet = false, noRegion = true),
        )
        assertEquals(
            EmptyAreaReason.NO_REGION,
            EmptyAreaRules.reason(false, online = false, serverNotSet = false, noRegion = true),
        )
    }

    @Test
    fun withoutAPortNothingIsAskedAndTheAreaIsNotDownloaded() {
        val vm = MapTilesViewModel(null, FakeNetwork())

        vm.onPosition(1.0, 2.0, null)

        assertEquals(EmptyAreaReason.NOT_DOWNLOADED, vm.uiState.value.reason)
    }

    @Test
    fun placeKeysAreOneSixteenthDegreeCells() {
        assertEquals(EmptyAreaRules.placeKey(12.01, 77.01), EmptyAreaRules.placeKey(12.05, 77.06))
        assertTrue(EmptyAreaRules.placeKey(12.01, 77.01) != EmptyAreaRules.placeKey(12.07, 77.01))
        assertEquals(-1 to -1, EmptyAreaRules.placeKey(-0.01, -0.01))
    }

    @Test
    fun theBoundsAreTheBoxAroundTheCentre() {
        val b = VisibleBoundsRules.of(0.0, 10.0, metresPerDp = 111.32, widthDp = 800f, heightDp = 1000f)

        assertNotNull(b)
        assertEquals(-0.5, b!!.south, 1e-6)
        assertEquals(0.5, b.north, 1e-6)
        assertEquals(10.0 - 0.4, b.west, 1e-6)
        assertEquals(10.0 + 0.4, b.east, 1e-6)
    }

    @Test
    fun theBoundsGrowWithLatitudeAndStayInsideTheWorld() {
        val near = VisibleBoundsRules.of(60.0, 10.0, 100.0, 400f, 400f)!!
        val equator = VisibleBoundsRules.of(0.0, 10.0, 100.0, 400f, 400f)!!
        assertTrue(near.east - near.west > equator.east - equator.west)

        val edge = VisibleBoundsRules.of(89.9, 179.9, 100_000.0, 400f, 400f)!!
        assertEquals(90.0, edge.north, 0.0)
        assertEquals(180.0, edge.east, 0.0)
    }

    @Test
    fun aBoxWithNoSizeGivesNoBounds() {
        assertNull(VisibleBoundsRules.of(0.0, 0.0, 10.0, 0f, 100f))
        assertNull(VisibleBoundsRules.of(0.0, 0.0, 0.0, 100f, 100f))
        assertNull(VisibleBoundsRules.of(Double.NaN, 0.0, 10.0, 100f, 100f))
    }
}
