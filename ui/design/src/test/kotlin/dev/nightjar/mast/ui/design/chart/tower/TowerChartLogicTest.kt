package dev.nightjar.mast.ui.design.chart.tower

import androidx.compose.ui.geometry.Size
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.component.protect.TowerPinKind
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The map projection and the geometry of the tower charts, without drawing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TowerChartLogicTest {
    private val phoneView = Size(390f, 732f)
    private val camera = TowerFixtures.camera

    // Projection

    @Test
    fun theCameraCentreIsTheViewCentreAndNorthIsUp() {
        val centre = camera.toScreen(camera.centre, phoneView, 1f)
        assertThat(centre.x).isWithin(TOLERANCE).of(195f)
        assertThat(centre.y).isWithin(TOLERANCE).of(366f)
        val north = camera.toScreen(TowerFixtures.at(0.0, 100.0), phoneView, 1f)
        val east = camera.toScreen(TowerFixtures.at(100.0, 0.0), phoneView, 1f)
        assertThat(north.y).isWithin(TOLERANCE).of(266f)
        assertThat(east.x).isWithin(TOLERANCE).of(295f)
    }

    @Test
    fun pixelsScaleWithDensityAndMetres() {
        assertThat(camera.metresToPixels(4.6, camera.centre, 1f)).isWithin(TOLERANCE).of(1f)
        assertThat(camera.metresToPixels(460.0, camera.centre, 3f)).isWithin(TOLERANCE).of(300f)
        val atDensity3 = camera.toScreen(TowerFixtures.at(100.0, 0.0), Size(1170f, 2196f), 3f)
        assertThat(atDensity3.x).isWithin(TOLERANCE * 3).of(585f + 300f)
    }

    @Test
    fun theShortWayRoundCrossesTheDateLine() {
        val east = MapCamera(GeoPoint(0.0, 179.99), 10.0)
        val across = east.toScreen(GeoPoint(0.0, -179.99), phoneView, 1f)
        // 0.02 degrees east is about 2.2 km, 222 dp at 10 m per dp.
        assertThat(across.x).isGreaterThan(195f)
        assertThat(across.x).isLessThan(195f + 300f)
    }

    @Test
    fun pointsOutOfTheMapRangeAreRefused() {
        assertThat(runCatching { GeoPoint(90.0, 0.0) }.isFailure).isTrue()
        assertThat(runCatching { GeoPoint(0.0, 181.0) }.isFailure).isTrue()
        assertThat(runCatching { GeoPoint(Double.NaN, 0.0) }.isFailure).isTrue()
        assertThat(runCatching { MapCamera(GeoPoint(0.0, 0.0), 0.0) }.isFailure).isTrue()
    }

    // Tower map geometry

    @Test
    fun theFixtureLandsOnTheDesignPixels() {
        val geometry = towerMapGeometry(TowerFixtures.map, camera, phoneView, 1f)
        val user = geometry.user
        assertThat(user).isNotNull()
        assertThat(user?.x ?: 0f).isWithin(TOLERANCE).of(205f)
        assertThat(user?.y ?: 0f).isWithin(TOLERANCE).of(238f)
        val home = geometry.pins.first { it.tower.kind == TowerPinKind.Known }
        assertThat(home.tip.x).isWithin(TOLERANCE).of(152.2f)
        assertThat(home.tip.y).isWithin(TOLERANCE).of(290.9f)
        assertThat(home.head.y).isWithin(TOLERANCE).of(290.9f - 21f)
        val new = geometry.pins.first { it.tower.kind == TowerPinKind.New }
        assertThat(new.tip.x).isWithin(TOLERANCE).of(276.1f)
        assertThat(new.tip.y).isWithin(TOLERANCE).of(175.5f)
        assertThat(geometry.servingLines).hasSize(1)
        assertThat(geometry.servingLines.single().to).isEqualTo(home.tip)
        assertThat(geometry.servingLines.single().sims).containsExactly(1)
        assertThat(geometry.wedge).isNotNull()
        assertThat(geometry.cells).hasSize(5)
        assertThat(geometry.focusLine).isNull()
        assertThat(geometry.timingRadius).isNull()
    }

    @Test
    fun theAccuracyCircleKeepsAVisibleSize() {
        // 8 m is under 2 dp at this scale, so the circle keeps its 14 dp minimum.
        val small = towerMapGeometry(TowerFixtures.map, camera, phoneView, 1f)
        assertThat(small.accuracyRadius).isWithin(TOLERANCE).of(14f)
        val wide = TowerFixtures.map.copy(user = TowerFixtures.user.copy(accuracyMetres = 460.0))
        assertThat(towerMapGeometry(wide, camera, phoneView, 1f).accuracyRadius).isWithin(TOLERANCE).of(100f)
        val bareUser = TowerFixtures.user.copy(accuracyMetres = null, headingDegrees = null)
        val none = TowerFixtures.map.copy(user = bareUser)
        val geometry = towerMapGeometry(none, camera, phoneView, 1f)
        assertThat(geometry.accuracyRadius).isEqualTo(0f)
        assertThat(geometry.wedge).isNull()
    }

    @Test
    fun pinsDrawKnownThenNewThenAlertAndTheFocusGetsTheDottedLine() {
        val geometry = towerMapGeometry(TowerFixtures.alertMap, camera, phoneView, 1f)
        val kinds = geometry.pins.map { it.tower.kind }
        assertThat(kinds.lastIndexOf(TowerPinKind.Known)).isLessThan(kinds.indexOf(TowerPinKind.New))
        assertThat(kinds.last()).isEqualTo(TowerPinKind.Alert)
        val focus = geometry.focusLine
        assertThat(focus).isNotNull()
        assertThat(focus?.second).isEqualTo(geometry.pins.last().tip)
        // 2.2 km at 4.6 m per dp, stretched by the tiny latitude of the phone.
        assertThat(geometry.timingRadius ?: 0f).isWithin(0.1f).of((2_200.0 / 4.6).toFloat())
    }

    @Test
    fun withoutALocationNoLineRingOrWedgeShows() {
        val geometry = towerMapGeometry(TowerFixtures.alertMap.copy(user = null), camera, phoneView, 1f)
        assertThat(geometry.user).isNull()
        assertThat(geometry.servingLines).isEmpty()
        assertThat(geometry.focusLine).isNull()
        assertThat(geometry.timingRadius).isNull()
        assertThat(geometry.wedge).isNull()
        assertThat(geometry.pins).hasSize(5)
    }

    @Test
    fun pinsAndCellsFarOffTheViewAreLeftOut() {
        val far = TowerFixtures.at(5_000.0, 0.0)
        val data = TowerFixtures.map.copy(
            towers = TowerFixtures.map.towers + MapTower(far, TowerPinKind.Known),
            seenCells = TowerFixtures.cells + SeenCell(far, used = true),
        )
        val geometry = towerMapGeometry(data, camera, phoneView, 1f)
        assertThat(geometry.pins).hasSize(2)
        assertThat(geometry.cells).hasSize(5)
        // A pin just past the edge stays, so its head does not pop in and out at the border.
        val edge = TowerFixtures.at(205.0, 0.0)
        val nearEdge = TowerFixtures.map.copy(towers = listOf(MapTower(edge, TowerPinKind.Known)))
        assertThat(towerMapGeometry(nearEdge, camera, phoneView, 1f).pins).hasSize(1)
    }

    @Test
    fun anEmptyViewGivesAnEmptyGeometryWithoutFailing() {
        val geometry = towerMapGeometry(TowerFixtures.map, camera, Size.Zero, 1f)
        assertThat(geometry.pins).isEmpty()
        assertThat(geometry.cells).isEmpty()
    }

    // Distance ring geometry

    private companion object {
        const val TOLERANCE = 0.05f
    }

    @Test
    fun theChartMarkGoesToTheServingAlertTowerFirst() {
        val recent = MapTower(TowerFixtures.at(0.0, 10.0), TowerPinKind.Alert, lastSeenMs = 2_000L)
        val serving =
            MapTower(TowerFixtures.at(0.0, 20.0), TowerPinKind.Alert, servingSims = setOf(1), lastSeenMs = 1L)
        assertThat(selectChartMark(listOf(recent, serving))).isSameInstanceAs(serving)
    }

    @Test
    fun withoutAServingAlertTowerTheMostRecentGetsTheChartMark() {
        val old = MapTower(TowerFixtures.at(0.0, 10.0), TowerPinKind.Alert, lastSeenMs = 1_000L)
        val unknown = MapTower(TowerFixtures.at(0.0, 30.0), TowerPinKind.Alert)
        val recent = MapTower(TowerFixtures.at(0.0, 20.0), TowerPinKind.Alert, lastSeenMs = 2_000L)
        assertThat(selectChartMark(listOf(old, unknown, recent))).isSameInstanceAs(recent)
        // A tie keeps the list order.
        val twin = old.copy(position = TowerFixtures.at(5.0, 5.0))
        assertThat(selectChartMark(listOf(old, twin))).isSameInstanceAs(old)
    }

    @Test
    fun onlyTheChosenAlertPinUsesTheSeverityGlyph() {
        val first = MapTower(TowerFixtures.at(0.0, 10.0), TowerPinKind.Alert, lastSeenMs = 2_000L)
        val second = MapTower(TowerFixtures.at(0.0, 20.0), TowerPinKind.Alert, lastSeenMs = 1_000L)
        val known = MapTower(TowerFixtures.at(0.0, 30.0), TowerPinKind.Known)
        val mark = selectChartMark(listOf(first, second, known))
        assertThat(pinGlyphFor(first, mark)).isEqualTo(VerdictKind.Bad)
        assertThat(pinGlyphFor(second, mark)).isEqualTo(VerdictKind.Info)
        assertThat(pinGlyphFor(known, mark)).isEqualTo(VerdictKind.Ok)
        assertThat(selectChartMark(listOf(known))).isNull()
    }
}
