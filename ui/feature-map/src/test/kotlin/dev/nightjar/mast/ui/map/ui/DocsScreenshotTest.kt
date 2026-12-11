package dev.nightjar.mast.ui.map.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NJ_DOCS_TALL_QUALIFIERS
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.map.cell.CellActions
import dev.nightjar.mast.ui.map.cell.CellScreen
import dev.nightjar.mast.ui.map.tower.LinkedIncident
import dev.nightjar.mast.ui.map.tower.TowerIdentifiers
import dev.nightjar.mast.ui.map.tower.TowerUiState
import dev.nightjar.mast.ui.map.tower.TowerUseItem
import dev.nightjar.mast.ui.map.tower.TrustRow
import dev.nightjar.mast.ui.map.tower.TrustSave
import dev.nightjar.mast.ui.map.vm.AddPlaceDraft
import dev.nightjar.mast.ui.map.vm.MapCell
import dev.nightjar.mast.ui.map.vm.MapCellDetail
import dev.nightjar.mast.ui.map.vm.MapContent
import dev.nightjar.mast.ui.map.vm.MapData
import dev.nightjar.mast.ui.map.vm.MapIncident
import dev.nightjar.mast.ui.map.vm.MapLayers
import dev.nightjar.mast.ui.map.vm.MapListTab
import dev.nightjar.mast.ui.map.vm.MapPanel
import dev.nightjar.mast.ui.map.vm.MapPlace
import dev.nightjar.mast.ui.map.vm.MapRange
import dev.nightjar.mast.ui.map.vm.MapSelection
import dev.nightjar.mast.ui.map.vm.MapUiState
import java.time.LocalDate
import java.time.ZoneOffset
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the Map tab: one phone screen each, in the dark theme,
 * through the shared harness.
 *
 * A JVM render has no native map tiles, so a flat street grid stands in for the base map. Every value is
 * synthetic: the test network 001-01, made-up cell numbers, and positions near latitude 0.5, longitude 0.5
 * in open sea, which are no real place.
 *
 * Plain test and verify runs skip this class. The record task with a filter on this class writes the images
 * to `build/outputs/docs-screens/`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class DocsScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val here = ViewCamera(BASE_LAT, BASE_LON, 15)

    // Saturday 2026-11-21 14:00 UTC.
    private val now = 1_795_269_600_000L

    private fun cell(
        id: Int,
        state: TowerState,
        net: NetType,
        dLat: Double,
        dLon: Double,
        linked: Boolean = false,
    ) = MapCell(
        cellKey = "lte:001-01:1:$id",
        cellId = 1000L + id,
        plmn = "001-01",
        netType = net,
        state = state,
        position = MapPosition(BASE_LAT + dLat, BASE_LON + dLon),
        rangeM = 800,
        placeName = null,
        linkedToIncident = linked,
        positionSource = if (id == 3) PositionSource.SIGNAL else PositionSource.DATABASE,
        uncertaintyM = 800,
        sim = SimSlot(id % 2),
        band = when (net) {
            NetType.NET_TYPE_NR_SA -> "n78"
            NetType.NET_TYPE_LTE -> "B3"
            else -> null
        },
        seenFromMs = now - (id * 40L + 20L) * 60_000L,
        seenToMs = if (id == 1) null else now - id * 30L * 60_000L,
        trustReason = when {
            linked -> TrustReason.LINKED_INCIDENT
            state == TowerState.KNOWN -> TrustReason.FAMILIAR
            state == TowerState.NEW -> TrustReason.NEW_CELL
            else -> TrustReason.NOT_SEEN
        },
        incidentType = if (linked) IncidentType.ENCRYPTION_OFF else null,
    )

    private val cells = listOf(
        cell(1, TowerState.KNOWN, NetType.NET_TYPE_LTE, 0.0030, -0.0040),
        cell(2, TowerState.KNOWN, NetType.NET_TYPE_NR_SA, -0.0020, 0.0050),
        cell(3, TowerState.NEW, NetType.NET_TYPE_LTE, 0.0060, 0.0030),
        cell(4, TowerState.UNTRUSTED, NetType.NET_TYPE_GSM, -0.0050, -0.0030, linked = true),
        cell(5, TowerState.SUSPECT, NetType.NET_TYPE_UMTS, 0.0005, 0.0010),
    )

    private val incidents = listOf(
        MapIncident(
            11,
            IncidentType.FORCED_2G,
            Verdict.LIKELY_ATTACK,
            now - 3_600_000L,
            MapPosition(BASE_LAT - 0.0045, BASE_LON - 0.0028),
            40,
            IncidentPositionSource.PHONE_FIX,
        ),
        MapIncident(
            12,
            IncidentType.ENCRYPTION_OFF,
            Verdict.WORTH_A_LOOK,
            now - 90_000_000L,
            MapPosition(BASE_LAT + 0.0040, BASE_LON + 0.0050),
            null,
            IncidentPositionSource.CELL,
        ),
    )

    private val places = listOf(
        MapPlace("Home", "Home", MapPosition(BASE_LAT - 0.0010, BASE_LON + 0.0040), 500, Level.GUARD),
        MapPlace("Office", "Office", MapPosition(BASE_LAT + 0.0080, BASE_LON), 250, Level.WATCH),
    )

    private fun pathPoints(): List<PathPoint> {
        val net = listOf(
            NetType.NET_TYPE_LTE,
            NetType.NET_TYPE_LTE,
            NetType.NET_TYPE_NR_SA,
            NetType.NET_TYPE_NR_SA,
            NetType.NET_TYPE_GSM,
            NetType.NET_TYPE_GSM,
        )
        val encrypted = listOf(true, true, true, true, false, null)
        return net.indices.map { i ->
            PathPoint(
                atMs = now - 3_600_000L + i * 120_000L,
                lat = BASE_LAT - 0.0060 + i * 0.0025,
                lon = BASE_LON - 0.0060 + i * 0.0022,
                netType = net[i],
                encrypted = encrypted[i],
            )
        }
    }

    private val data = MapData(
        cells = cells,
        incidents = incidents,
        places = places,
        path = pathPoints(),
        pathThinned = false,
        hexes = emptyList(),
        hexesThinned = false,
        locationAvailable = true,
        withoutPosition = 0,
        partial = false,
        history = emptyList(),
    )

    private fun ready(
        sheet: MapSheetHeight = MapSheetHeight.Peek,
        tab: MapListTab = MapListTab.CELLS,
        selection: MapSelection = MapSelection.None,
        panel: MapPanel = MapPanel.NONE,
        addPlace: AddPlaceDraft? = null,
    ) = MapUiState(
        range = MapRange.WEEK,
        sim = null,
        check = null,
        layers = MapLayers(history = false),
        tab = tab,
        sheet = sheet,
        panel = panel,
        selection = selection,
        addPlace = addPlace,
        content = MapContent.Ready(data),
        dataStatus = null,
    )

    private val actions = MapScreenActions(
        onSettled = {},
        onRange = {}, onTab = {}, onSheet = {}, onPinCell = {}, onListCell = {},
        onPinIncident = {}, onListIncident = {},
        onPinPlace = {}, onListPlace = {}, onHex = {}, onClearSelection = {}, onClearCheck = {}, onOpenCell = {},
        onOpenIncident = {}, onOpenLayers = {}, onLayers = {}, onClosePanel = {}, onAddPlace = {}, onPlaceName = {},
        onPlaceLevel = {}, onPlaceRadius = {}, onSavePlace = {}, onAllowLocation = {}, onLocate = {}, onPan = {},
    )

    private val user = MapUser(MapPosition(BASE_LAT + 0.0010, BASE_LON - 0.0010), 35.0)

    /** A flat stand-in for the base map: a street grid, so the layers have something to sit on. */
    @Composable
    private fun StandInSurface() {
        Canvas(Modifier.fillMaxSize()) {
            val step = 64.dp.toPx()
            val line = Color.Gray.copy(alpha = 0.25f)
            var x = 0f
            while (x < size.width) {
                drawLine(line, Offset(x, 0f), Offset(x, size.height), 3.dp.toPx())
                x += step
            }
            var y = 0f
            while (y < size.height) {
                drawLine(line, Offset(0f, y), Offset(size.width, y), 3.dp.toPx())
                y += step * 1.3f
            }
        }
    }

    private fun shot(name: String, state: MapUiState) = screenshots.njDocsScreenshot(name) {
        MapScreen(
            state = state,
            user = user,
            following = false,
            camera = { here },
            onCamera = {},
            actions = actions,
            mapNote = null,
            mapSurface = { _, _ -> StandInSurface() },
        )
    }

    @Test
    fun peek() = shot("map", ready())

    @Test
    fun cells() = shot("map-cells", ready(sheet = MapSheetHeight.Half))

    @Test
    fun alerts() = shot("map-alerts", ready(sheet = MapSheetHeight.Half, tab = MapListTab.INCIDENTS))

    @Test
    fun places() = shot("map-places", ready(sheet = MapSheetHeight.Half, tab = MapListTab.PLACES))

    @Test
    fun cellCard() = shot(
        "map-cell-card",
        ready(sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:4")).copy(
            cellDetail = MapCellDetail(
                cellKey = "lte:001-01:1:4",
                firstSeenMs = now - 5 * 60_000L,
                lastSeenMs = now - 3 * 60_000L,
                days = (6 downTo 0).map { LocalDate.of(2026, 11, 21).minusDays(it.toLong()) },
                usesPerDay = listOf(0, 0, 0, 0, 0, 0, 1),
            ),
        ),
    )

    @Test
    fun layers() = shot("map-layers", ready(panel = MapPanel.LAYERS))

    @Test
    fun addPlace() = shot(
        "map-add-place",
        ready(
            panel = MapPanel.ADD_PLACE,
            addPlace = AddPlaceDraft(MapPosition(BASE_LAT, BASE_LON), "Home", Level.LOCKDOWN, 1_000),
        ),
    )

    // The cell screen, opened from a cell card or an alert. Synthetic cell numbers on the test network.

    private val day = 86_400_000L
    private val hour = 3_600_000L

    private fun use(daysAgo: Int, hours: Long, net: NetType = NetType.NET_TYPE_NR_SA) =
        TowerUseItem(0, now - daysAgo * day - hours * hour, now - daysAgo * day, net)

    private val knownCell = TowerUiState.Ready(
        cellKey = "nr:001-01:1201:31205",
        trusted = true,
        isNew = false,
        placeName = "Test Street",
        checks = TrustCheckKind.entries.map {
            if (it == TrustCheckKind.DISTANCE) {
                TrustRow(it, CheckResult.NOT_CHECKED, notMeasuredOn5g = true)
            } else {
                TrustRow(it, CheckResult.PASS)
            }
        },
        linkedIncident = null,
        uses = listOf(13, 12, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1, 0).mapIndexed { i, d -> use(d, 6L + (i % 5) * 4L) },
        claimedMetres = null,
        measuredMetres = null,
        identifiers = TowerIdentifiers(
            NetType.NET_TYPE_NR_SA, "001-01", 1201L, 31205L, 641280, 211, null, now - 27 * day,
        ),
        trustSave = TrustSave.IDLE,
        nowMs = now,
        position = MapPosition(BASE_LAT, BASE_LON),
        uncertaintyM = 400,
        lastSeenMs = now - 60_000L,
    )

    private val untrustedCell = knownCell.copy(
        cellKey = "gsm:001-01:1234:50117",
        trusted = false,
        isNew = true,
        checks = listOf(
            TrustRow(TrustCheckKind.SEEN_BEFORE, CheckResult.FAIL),
            TrustRow(TrustCheckKind.DISTANCE, CheckResult.FAIL),
            TrustRow(TrustCheckKind.BAND, CheckResult.FAIL),
            TrustRow(TrustCheckKind.NEIGHBOURS, CheckResult.FAIL),
            TrustRow(TrustCheckKind.ENCRYPTION, CheckResult.FAIL),
        ),
        linkedIncident = 7L,
        uses = listOf(use(0, 1, net = NetType.NET_TYPE_GSM)),
        claimedMetres = 300,
        measuredMetres = 2_000,
        identifiers = TowerIdentifiers(NetType.NET_TYPE_GSM, "001-01", 1234L, 50117L, 62, 21, 2_000, now - hour),
        uncertaintyM = 1_200,
        lastSeenMs = now - 3_000_000L,
        incident = LinkedIncident(
            id = 7L,
            type = IncidentType.ENCRYPTION_OFF,
            verdict = Verdict.LIKELY_ATTACK,
            startMs = now - 7 * 60_000L,
            endMs = now - 3 * 60_000L,
            sims = listOf(0),
        ),
    )

    private val noCellActions = CellActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {})

    private fun cellShot(name: String, state: TowerUiState) = screenshots.njDocsScreenshot(name) {
        CellScreen(state, noCellActions, zone = ZoneOffset.UTC, user = null)
    }

    @Test
    fun cellKnown() = cellShot("cell-known", knownCell)

    @Test
    fun cellUntrusted() = cellShot("cell-untrusted", untrustedCell)

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun cellKnownWhole() = screenshots.njDocsScreenshot("cell-known-whole", tall = true) {
        CellScreen(knownCell, noCellActions, zone = ZoneOffset.UTC, user = null)
    }

    private companion object {
        /** A synthetic map centre in open sea. It is no real place. */
        const val BASE_LAT = 0.5
        const val BASE_LON = 0.5
    }
}
