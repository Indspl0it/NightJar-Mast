package dev.nightjar.mast.ui.map.vm

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.PositionedIncident
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.core.api.read.TowerUse
import dev.nightjar.mast.core.api.read.fakes.FakeMapDataStatusFeed
import dev.nightjar.mast.core.api.read.fakes.FakeMapPathReader
import dev.nightjar.mast.core.api.read.fakes.FakePlaceReader
import dev.nightjar.mast.core.api.read.fakes.FakePositionedIncidentReader
import dev.nightjar.mast.core.api.read.fakes.ReadModelSeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.NetType
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class MapViewModelTest {

    private class FakeTowers : TowerReader {
        val towers = MutableStateFlow<List<MapTower>>(emptyList())
        val spans = mutableListOf<TimeSpan>()
        var failing = false

        val details = mutableMapOf<String, MutableStateFlow<TowerDetail?>>()
        val detailReads = mutableListOf<String>()

        override fun tower(cellKey: String): Flow<TowerDetail?> {
            detailReads += cellKey
            return details.getOrPut(cellKey) { MutableStateFlow(null) }
        }

        override fun towers(filter: TowerFilter, span: TimeSpan): Flow<List<MapTower>> {
            spans += span
            return if (failing) flow { throw IllegalStateException("read failed") } else towers
        }
    }

    private class FixedClock(private val now: Long) : MapClock {
        override fun nowMillis(): Long = now

        override fun zone(): ZoneId = ZoneOffset.UTC
    }

    /** A clock that the test moves, with the date change events that the system sends. */
    private class RollingClock(var now: Long) : MapClock {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        override fun nowMillis(): Long = now

        override fun zone(): ZoneId = ZoneOffset.UTC

        override fun dateChanges(): Flow<Unit> = changes
    }

    private class FakeLayerStore(var saved: MapLayers = MapLayers()) : MapLayerStore {
        val gate = CompletableDeferred<Unit>().also { it.complete(Unit) }
        val writes = mutableListOf<MapLayers>()

        override suspend fun load(): MapLayers {
            gate.await()
            return saved
        }

        override suspend fun save(layers: MapLayers) {
            writes += layers
            saved = layers
        }
    }

    private class FakeWriter(var result: PlaceWriteResult = PlaceWriteResult.Saved("Place A")) : MapPlaceWriter {
        val calls = mutableListOf<List<Any>>()
        var throwing = false

        override suspend fun add(name: String, at: MapPosition, level: Level, radiusM: Int): PlaceWriteResult {
            calls += listOf(name, at, level, radiusM)
            if (throwing) throw IllegalStateException("store failed")
            return result
        }
    }

    // Saturday 2026-11-21 14:00 UTC.
    private val now = 1_795_269_600_000L
    private val towers = FakeTowers()
    private val store = FakeLayerStore()
    private val writer = FakeWriter()
    private val incidents = FakePositionedIncidentReader()
    private val places = FakePlaceReader()
    private val path = FakeMapPathReader()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun tower(id: Int, trust: TowerTrust, lat: Double? = 10.0, lon: Double? = 70.0, linked: Boolean = false) =
        MapTower(
            tower = TowerRef("lte:001-01:1:$id", NetType.NET_TYPE_LTE, placeName = "Place $id", trust = trust),
            lat = lat,
            lon = lon,
            linkedToIncident = linked,
        )

    private fun viewModel(
        source: TowerReader? = towers,
        status: FakeMapDataStatusFeed? = null,
        withWriter: Boolean = true,
        paths: FakeMapPathReader = path,
        clock: MapClock = FixedClock(now),
    ) = MapViewModel(
        Optional.ofNullable(source),
        paths,
        incidents,
        places,
        Optional.ofNullable(status),
        if (withWriter) Optional.of(writer) else Optional.empty(),
        store,
        clock,
    )

    /** The next state that is not loading. */
    private suspend fun ReceiveTurbine<MapUiState>.settled(): MapUiState {
        while (true) {
            val item = awaitItem()
            if (item.content != MapContent.Loading) return item
        }
    }

    private fun MapUiState.data(): MapData = (content as MapContent.Ready).data

    @Test
    fun theWeekIsTheDefaultRangeAndSpansSevenLocalDays() = runTest {
        towers.towers.value = listOf(tower(1, TowerTrust.TRUSTED))
        val vm = viewModel()
        vm.uiState.test {
            val state = settled()
            assertThat(state.range).isEqualTo(MapRange.WEEK)
            assertThat(state.data().cells).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
        val span = towers.spans.last()
        // 2026-11-15 00:00 UTC to 2026-11-22 00:00 UTC.
        assertThat(span.endMs - span.startMs).isEqualTo(7 * 86_400_000L)
        assertThat(span.endMs % 86_400_000L).isEqualTo(0L)
    }

    @Test
    fun aMapOpenPastMidnightMovesTheRangeToTheNewDay() = runTest {
        towers.towers.value = listOf(tower(1, TowerTrust.TRUSTED))
        val clock = RollingClock(now)
        val vm = viewModel(clock = clock)
        vm.uiState.test {
            settled()
            val before = towers.spans.last()
            // 2026-11-22 00:00:30 UTC: the system sends the date change.
            clock.now = before.endMs + 30_000L
            clock.changes.emit(Unit)
            testScheduler.runCurrent()
            // The cells are the same, so the screen state may not change; the read of the new day is the proof.
            val after = towers.spans.last()
            assertThat(after.endMs - before.endMs).isEqualTo(86_400_000L)
            assertThat(after.startMs - before.startMs).isEqualTo(86_400_000L)
            // A date change event inside the same day reads nothing again.
            val reads = towers.spans.size
            clock.changes.emit(Unit)
            testScheduler.runCurrent()
            assertThat(towers.spans.size).isEqualTo(reads)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theRouteSetsRangeSimCheckAndSelection() = runTest {
        val key = "lte:001-01:1:7"
        towers.towers.value = listOf(MapTower(TowerRef(key, NetType.NET_TYPE_LTE, trust = TowerTrust.NEW), 10.0, 70.0))
        val vm = viewModel()
        vm.uiState.test {
            vm.onRoute(Route.Map(range = "30d", focusCellKey = key, simSlot = 1, checkId = CheckKind.ENCRYPTION.key))
            val state = expectMostRecentItem()
            assertThat(state.range).isEqualTo(MapRange.MONTH)
            assertThat(state.sim).isEqualTo(SimSlot(1))
            assertThat(state.check).isEqualTo(CheckKind.ENCRYPTION)
            assertThat(state.selection).isEqualTo(MapSelection.Cell(key))
            assertThat(state.sheet).isEqualTo(MapSheetHeight.Half)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theRouteFocusMovesTheCameraOnceTheCellIsKnown() = runTest {
        val key = "lte:001-01:1:7"
        towers.towers.value = listOf(MapTower(TowerRef(key, NetType.NET_TYPE_LTE, trust = TowerTrust.NEW), 10.01, 70.01))
        val vm = viewModel()
        vm.uiState.test {
            vm.onRoute(Route.Map(focusCellKey = key))
            var state = expectMostRecentItem()
            if (state.focus == null) state = settled()
            assertThat(state.focus?.position).isEqualTo(MapPosition(10.01, 70.01))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aRouteCellThatIsNotInTheRangeGivesNoCameraMove() = runTest {
        towers.towers.value = listOf(tower(1, TowerTrust.TRUSTED))
        val vm = viewModel()
        vm.uiState.test {
            vm.onRoute(Route.Map(focusCellKey = "lte:001-01:1:99"))
            val state = settled()
            assertThat(state.focus).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theMonthReadsHexesAndTheOtherRangesReadThePath() = runTest {
        val hexes = mapOf<SimSlot?, List<dev.nightjar.mast.core.api.read.HexCell>>(null to ReadModelSeed.hexCells())
        val points = mapOf<SimSlot?, List<PathPoint>>(
            null to listOf(
                PathPoint(now - 3_600_000L, 10.0, 70.0, NetType.NET_TYPE_LTE),
                PathPoint(now - 3_000_000L, 10.01, 70.01, NetType.NET_TYPE_LTE),
            ),
        )
        val vm = viewModel(paths = FakeMapPathReader(points = points, hexes = hexes))
        towers.towers.value = listOf(tower(1, TowerTrust.TRUSTED))
        vm.uiState.test {
            val week = settled()
            assertThat(week.data().path).hasSize(2)
            assertThat(week.data().hexes).isEmpty()
            vm.selectRange(MapRange.MONTH)
            val month = settled()
            assertThat(month.data().path).isEmpty()
            assertThat(month.data().hexes).isNotEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun noTowerReaderGivesUnavailableNeverAFault() = runTest {
        val vm = viewModel(source = null)
        vm.uiState.test {
            assertThat(settled().content).isEqualTo(MapContent.Unavailable)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFailedCellReadGivesUnavailable() = runTest {
        towers.failing = true
        val vm = viewModel()
        vm.uiState.test {
            assertThat(settled().content).isEqualTo(MapContent.Unavailable)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aRangeWithNothingIsReadyAndEmpty() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            val state = settled()
            assertThat(state.data().isEmpty).isTrue()
            assertThat(state.data().partial).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anIncidentWithoutAPositionIsCountedNotDrawn() = runTest {
        incidents.set(
            listOf(
                PositionedIncident(1, IncidentType.FORCED_2G.key, Verdict.LIKELY_ATTACK, now - 1_000, MapPosition(10.0, 70.0), 30, IncidentPositionSource.PHONE_FIX),
            ),
            withoutPosition = 3,
        )
        val vm = viewModel()
        vm.uiState.test {
            val data = settled().data()
            assertThat(data.incidents).hasSize(1)
            assertThat(data.withoutPosition).isEqualTo(3)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theCheckFilterKeepsOnlyIncidentsOfThatFamily() = runTest {
        incidents.set(
            listOf(
                PositionedIncident(1, IncidentType.FORCED_2G.key, Verdict.LIKELY_ATTACK, now - 1_000, MapPosition(10.0, 70.0), null, IncidentPositionSource.CELL),
                PositionedIncident(2, IncidentType.ENCRYPTION_OFF.key, Verdict.WORTH_A_LOOK, now - 2_000, MapPosition(10.0, 70.0), null, IncidentPositionSource.CELL),
            ),
        )
        val vm = viewModel()
        vm.uiState.test {
            assertThat(settled().data().incidents).hasSize(2)
            vm.onRoute(Route.Map(checkId = CheckKind.ENCRYPTION.key))
            val data = settled().data()
            assertThat(data.incidents.map { it.id }).containsExactly(2L)
            vm.clearCheckFilter()
            val all = settled().data()
            assertThat(all.incidents).hasSize(2)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theCheckFilterUsesTheReaderFamilyBeforeTheIncidentType() = runTest {
        incidents.set(
            listOf(
                // A forced-2G incident whose strongest finding is an encryption finding: Status lists it under Encryption.
                PositionedIncident(
                    1, IncidentType.FORCED_2G.key, Verdict.LIKELY_ATTACK, now - 1_000, MapPosition(10.0, 70.0), null,
                    IncidentPositionSource.CELL, family = CheckKind.ENCRYPTION,
                ),
                PositionedIncident(2, IncidentType.FORCED_2G.key, Verdict.WORTH_A_LOOK, now - 2_000, MapPosition(10.0, 70.0), null, IncidentPositionSource.CELL),
            ),
        )
        val vm = viewModel()
        vm.uiState.test {
            assertThat(settled().data().incidents).hasSize(2)
            vm.onRoute(Route.Map(checkId = CheckKind.ENCRYPTION.key))
            assertThat(settled().data().incidents.map { it.id }).containsExactly(1L)
            vm.onRoute(Route.Map(checkId = CheckKind.NETWORK_TYPE.key))
            assertThat(settled().data().incidents.map { it.id }).containsExactly(2L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun checkKindFollowsTheIncidentType() {
        assertThat(checkKindOf(IncidentType.ENCRYPTION_OFF)).isEqualTo(CheckKind.ENCRYPTION)
        assertThat(checkKindOf(IncidentType.FORCED_2G)).isEqualTo(CheckKind.NETWORK_TYPE)
        assertThat(checkKindOf(null)).isNull()
    }

    @Test
    fun aPinTapSelectsAndOpensTheSheetToHalf() = runTest {
        towers.towers.value = listOf(tower(1, TowerTrust.UNTRUSTED))
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.selectCell("lte:001-01:1:1")
            val state = expectMostRecentItem()
            assertThat(state.selection).isEqualTo(MapSelection.Cell("lte:001-01:1:1"))
            assertThat(state.sheet).isEqualTo(MapSheetHeight.Half)
            assertThat(state.focus).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aListTapAlsoMovesTheCameraAndEachRequestIsNew() = runTest {
        towers.towers.value = listOf(tower(1, TowerTrust.TRUSTED, lat = 10.05, lon = 70.05))
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.selectCell("lte:001-01:1:1", focus = true)
            val first = expectMostRecentItem().focus!!
            vm.selectCell("lte:001-01:1:1", focus = true)
            val second = expectMostRecentItem().focus!!
            assertThat(first.position).isEqualTo(MapPosition(10.05, 70.05))
            assertThat(second.token).isGreaterThan(first.token)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun clearingTheSelectionReturnsTheSheetToThePeek() = runTest {
        towers.towers.value = listOf(tower(1, TowerTrust.TRUSTED))
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.selectCell("lte:001-01:1:1")
            vm.clearSelection()
            val state = expectMostRecentItem()
            assertThat(state.selection).isEqualTo(MapSelection.None)
            assertThat(state.sheet).isEqualTo(MapSheetHeight.Peek)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun changingTheRangeDropsTheSelection() = runTest {
        towers.towers.value = listOf(tower(1, TowerTrust.TRUSTED))
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.selectCell("lte:001-01:1:1")
            vm.selectRange(MapRange.DAY)
            assertThat(expectMostRecentItem().selection).isEqualTo(MapSelection.None)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun layerSwitchesSaveAtOnce() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.updateLayers { it.copy(history = true, places = false) }
            val state = expectMostRecentItem()
            assertThat(state.layers.history).isTrue()
            assertThat(state.layers.places).isFalse()
            assertThat(store.writes.last()).isEqualTo(state.layers)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun savedLayersLoadAtStart() = runTest {
        store.saved = MapLayers(cells = false, path = true, incidents = false, places = true, history = false)
        val vm = viewModel()
        vm.uiState.test {
            assertThat(settled().layers.cells).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aSwitchThatTheUserFlippedBeforeTheSavedLayersCameBackWins() = runTest {
        val late = FakeLayerStore(MapLayers(cells = false))
        val gate = CompletableDeferred<Unit>()
        val slow = object : MapLayerStore by late {
            override suspend fun load(): MapLayers {
                gate.await()
                return late.saved
            }
        }
        val vm = MapViewModel(
            Optional.of(towers), path, incidents, places, Optional.empty(), Optional.empty(), slow, FixedClock(now),
        )
        vm.uiState.test {
            settled()
            vm.updateLayers { it.copy(history = true) }
            gate.complete(Unit)
            val state = expectMostRecentItem()
            assertThat(state.layers.history).isTrue()
            assertThat(state.layers.cells).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun layersAndAddPlaceSheetsOpenAndClose() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.openLayers()
            assertThat(expectMostRecentItem().panel).isEqualTo(MapPanel.LAYERS)
            vm.startAddPlace(MapPosition(10.0, 70.0))
            val adding = expectMostRecentItem()
            assertThat(adding.panel).isEqualTo(MapPanel.ADD_PLACE)
            assertThat(adding.addPlace?.at).isEqualTo(MapPosition(10.0, 70.0))
            vm.closePanel()
            val closed = expectMostRecentItem()
            assertThat(closed.panel).isEqualTo(MapPanel.NONE)
            assertThat(closed.addPlace).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aPlaceNeedsANameBeforeItSaves() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.startAddPlace(MapPosition(10.0, 70.0))
            vm.savePlace()
            assertThat(writer.calls).isEmpty()
            vm.setPlaceName("   ")
            vm.savePlace()
            assertThat(writer.calls).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aSavedPlaceClosesTheSheetAndSelectsThePlace() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.startAddPlace(MapPosition(10.0, 70.0))
            vm.setPlaceName("  Place A ")
            vm.setPlaceLevel(Level.LOCKDOWN)
            vm.setPlaceRadius(1_000)
            vm.savePlace()
            val state = expectMostRecentItem()
            assertThat(writer.calls.single()).containsExactly("Place A", MapPosition(10.0, 70.0), Level.LOCKDOWN, 1_000).inOrder()
            assertThat(state.panel).isEqualTo(MapPanel.NONE)
            assertThat(state.selection).isEqualTo(MapSelection.Place("Place A"))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFullPlaceListKeepsTheSheetOpenWithTheFullMessage() = runTest {
        writer.result = PlaceWriteResult.Full
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.startAddPlace(MapPosition(10.0, 70.0))
            vm.setPlaceName("Place A")
            vm.savePlace()
            val state = expectMostRecentItem()
            assertThat(state.addPlace?.save).isEqualTo(PlaceSaveState.FULL)
            assertThat(state.panel).isEqualTo(MapPanel.ADD_PLACE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFailedOrThrowingStoreIsReportedNotRetried() = runTest {
        writer.throwing = true
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.startAddPlace(MapPosition(10.0, 70.0))
            vm.setPlaceName("Place A")
            vm.savePlace()
            assertThat(expectMostRecentItem().addPlace?.save).isEqualTo(PlaceSaveState.FAILED)
            assertThat(writer.calls).hasSize(1)
            // Editing the name clears the message.
            vm.setPlaceName("Place A 2")
            assertThat(expectMostRecentItem().addPlace?.save).isEqualTo(PlaceSaveState.IDLE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun withNoWriterTheSaveFailsPlainly() = runTest {
        val vm = viewModel(withWriter = false)
        vm.uiState.test {
            settled()
            vm.startAddPlace(MapPosition(10.0, 70.0))
            vm.setPlaceName("Place A")
            vm.savePlace()
            assertThat(expectMostRecentItem().addPlace?.save).isEqualTo(PlaceSaveState.FAILED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun placeNamesAreCapped() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.startAddPlace(MapPosition(10.0, 70.0))
            vm.setPlaceName("x".repeat(100))
            assertThat(expectMostRecentItem().addPlace?.name).hasLength(40)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theMapDataStatusComesFromTheFeedWhenThereIsOne() = runTest {
        val feed = FakeMapDataStatusFeed(MapDataStatus.NotDownloaded(online = false))
        val vm = viewModel(status = feed)
        vm.uiState.test {
            assertThat(settled().dataStatus).isEqualTo(MapDataStatus.NotDownloaded(online = false))
            feed.setStatus(MapDataStatus.Downloading("Karnataka", 40))
            assertThat(expectMostRecentItem().dataStatus).isEqualTo(MapDataStatus.Downloading("Karnataka", 40))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun withNoFeedTheStatusIsNullAndNeverAFault() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            assertThat(settled().dataStatus).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun placesShowWithTheirLevel() = runTest {
        val vm = MapViewModel(
            Optional.of(towers), path, incidents,
            FakePlaceReader(listOf(PlaceSummary("Place A", "Place A", 10.0, 70.0, 500, Level.GUARD))),
            Optional.empty(), Optional.empty(), store, FixedClock(now),
        )
        vm.uiState.test {
            val place = settled().data().places.single()
            assertThat(place.level).isEqualTo(Level.GUARD)
            assertThat(place.radiusM).isEqualTo(500)
            cancelAndIgnoreRemainingEvents()
        }
    }
    @Test
    fun aSelectedCellGetsItsFirstAndLastSightingAndItsUsesPerDay() = runTest {
        val key = "lte:001-01:1:7"
        val day = 86_400_000L
        // 2026-11-15 00:00 UTC is the first day of the week before now.
        val weekStart = now - now % day - 6 * day
        towers.towers.value = listOf(MapTower(TowerRef(key, NetType.NET_TYPE_LTE, trust = TowerTrust.NEW), 10.0, 70.0))
        towers.details[key] = MutableStateFlow(
            TowerDetail(
                tower = TowerRef(key, NetType.NET_TYPE_LTE, trust = TowerTrust.NEW),
                record = TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 1, cid = 7, firstSeenMs = weekStart - 3 * day, lastSeenMs = now - 60_000L),
                checks = emptyList(),
                uses = listOf(
                    TowerUse(SimSlot(0), TimeSpan(weekStart - day, weekStart + 3_600_000L), NetType.NET_TYPE_LTE),
                    TowerUse(SimSlot(0), TimeSpan(weekStart + 2 * day, weekStart + 2 * day + 60_000L), NetType.NET_TYPE_LTE),
                    TowerUse(SimSlot(1), TimeSpan(weekStart + 2 * day + 120_000L, weekStart + 2 * day + 180_000L), NetType.NET_TYPE_LTE),
                ),
            ),
        )
        val vm = viewModel()
        vm.uiState.test {
            settled()
            vm.selectCell(key)
            val detail = expectMostRecentItem().cellDetail
            assertThat(detail).isNotNull()
            assertThat(detail!!.cellKey).isEqualTo(key)
            assertThat(detail.firstSeenMs).isEqualTo(weekStart - 3 * day)
            assertThat(detail.lastSeenMs).isEqualTo(now - 60_000L)
            assertThat(detail.days).hasSize(7)
            assertThat(detail.usesPerDay).containsExactly(1, 0, 2, 0, 0, 0, 0).inOrder()
            assertThat(detail.uses).isEqualTo(3)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theCellHistoryIsReadOnlyWhileACellIsSelected() = runTest {
        val key = "lte:001-01:1:7"
        towers.towers.value = listOf(MapTower(TowerRef(key, NetType.NET_TYPE_LTE, trust = TowerTrust.NEW), 10.0, 70.0))
        val vm = viewModel()
        vm.uiState.test {
            settled()
            assertThat(towers.detailReads).isEmpty()
            vm.selectCell(key)
            expectMostRecentItem()
            assertThat(towers.detailReads).containsExactly(key)
            vm.clearSelection()
            assertThat(expectMostRecentItem().cellDetail).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFailedCellHistoryReadLeavesTheCardWithItsOtherFacts() = runTest {
        val key = "lte:001-01:1:7"
        towers.towers.value = listOf(MapTower(TowerRef(key, NetType.NET_TYPE_LTE, trust = TowerTrust.NEW), 10.0, 70.0))
        val failing = object : TowerReader by towers {
            override fun tower(cellKey: String): Flow<TowerDetail?> = flow { throw IllegalStateException("read failed") }
        }
        val vm = viewModel(source = failing)
        vm.uiState.test {
            settled()
            vm.selectCell(key)
            val state = expectMostRecentItem()
            assertThat(state.cellDetail).isNull()
            assertThat(state.selection).isEqualTo(MapSelection.Cell(key))
            assertThat(state.content).isInstanceOf(MapContent.Ready::class.java)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
