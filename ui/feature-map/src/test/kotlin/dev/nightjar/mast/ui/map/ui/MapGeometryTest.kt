package dev.nightjar.mast.ui.map.ui

import androidx.compose.ui.geometry.Offset
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.ui.map.vm.MapCell
import nightjar.contract.v1.NetType
import org.junit.Test

class MapGeometryTest {
    private val camera = ViewCamera(12.9, 77.6, 15)
    private val view = MapViewport(camera, widthDp = 400f, heightDp = 800f, bottomInsetDp = 200f)

    private fun cell(id: Int, lat: Double?, lon: Double?) = MapCell(
        cellKey = "lte:001-01:1:$id",
        cellId = id.toLong(),
        plmn = "001-01",
        netType = NetType.NET_TYPE_LTE,
        state = TowerState.KNOWN,
        position = if (lat != null && lon != null) MapPosition(lat, lon) else null,
        rangeM = null,
        placeName = null,
        linkedToIncident = false,
    )

    @Test
    fun cameraCentreIsInTheMiddleOfTheMapAboveTheSheet() {
        val at = view.offset(camera.centre)
        assertThat(at.x).isWithin(0.01f).of(200f)
        assertThat(at.y).isWithin(0.01f).of(300f)
    }

    @Test
    fun positionRoundTripsThroughTheScreen() {
        val point = MapPosition(12.9031, 77.6044)
        val back = view.position(view.offset(point).x, view.offset(point).y)
        assertThat(back.lat).isWithin(1e-6).of(point.lat)
        assertThat(back.lon).isWithin(1e-6).of(point.lon)
    }

    @Test
    fun northIsUpAndEastIsRight() {
        val north = view.offset(MapPosition(12.91, 77.6))
        val east = view.offset(MapPosition(12.9, 77.61))
        assertThat(north.y).isLessThan(300f)
        assertThat(east.x).isGreaterThan(200f)
    }

    @Test
    fun panMovesTheCameraOppositeToTheFinger() {
        val moved = view.panned(dxDp = 50f, dyDp = 0f)
        assertThat(moved.lon).isLessThan(camera.lon)
        assertThat(moved.lat).isEqualTo(camera.lat)
        val down = view.panned(dxDp = 0f, dyDp = 50f)
        assertThat(down.lat).isGreaterThan(camera.lat)
    }

    @Test
    fun panStaysOnTheEarth() {
        val pole = MapViewport(ViewCamera(84.9, 179.9, 3), 400f, 800f)
        val moved = pole.panned(-4000f, -4000f)
        assertThat(moved.lat).isAtMost(85.0)
        assertThat(moved.lon).isAtMost(180.0)
    }

    @Test
    fun metresToDpMatchesTheScale() {
        val dp = view.metresToDp(view.metresPerDp * 40.0)
        assertThat(dp).isWithin(0.01f).of(40f)
    }

    @Test
    fun cellsBelowTheClusterLevelJoinAndAboveItStayAlone() {
        val near = listOf(cell(1, 12.9, 77.6), cell(2, 12.9001, 77.6001), cell(3, 12.9002, 77.6))
        val far = MapViewport(ViewCamera(12.9, 77.6, 12), 400f, 800f)
        val groups = groupPins(near, far)
        assertThat(groups).hasSize(1)
        assertThat(groups.first().isCluster).isTrue()
        assertThat(groups.first().cells).hasSize(3)
        val close = MapViewport(ViewCamera(12.9, 77.6, 17), 400f, 800f)
        assertThat(groupPins(near, close).map { it.cells.size }).containsExactly(1, 1, 1)
    }

    @Test
    fun cellsWithoutPositionOrOffScreenAreLeftOut() {
        val cells = listOf(cell(1, null, null), cell(2, 40.0, 100.0), cell(3, 12.9, 77.6))
        val groups = groupPins(cells, view)
        assertThat(groups.flatMap { it.cells }.map { it.cellId }).containsExactly(3L)
    }

    @Test
    fun fitCameraShowsEveryPointInsideThePadding() {
        val points = listOf(MapPosition(12.90, 77.60), MapPosition(12.95, 77.66))
        val fit = fitCamera(points, 400f, 800f, bottomInsetDp = 200f, paddingDp = 48f)!!
        val box = MapViewport(fit, 400f, 800f, 200f)
        points.forEach { point ->
            val at = box.offset(point)
            assertThat(at.x).isAtLeast(48f)
            assertThat(at.x).isAtMost(400f - 48f)
            assertThat(at.y).isAtLeast(48f)
            assertThat(at.y).isAtMost(800f - 200f - 48f)
        }
        assertThat(fit.zoom).isAtMost(MapZoom.FOCUS)
    }

    @Test
    fun fitCameraForOnePointStopsAtTheFocusLevel() {
        val fit = fitCamera(listOf(MapPosition(12.9, 77.6)), 400f, 800f)!!
        assertThat(fit.zoom).isEqualTo(MapZoom.FOCUS)
        assertThat(fit.lat).isEqualTo(12.9)
    }

    @Test
    fun fitCameraWithNoPointsOrNoSizeGivesNothing() {
        assertThat(fitCamera(emptyList(), 400f, 800f)).isNull()
        assertThat(fitCamera(listOf(MapPosition(1.0, 1.0)), 0f, 800f)).isNull()
    }

    @Test
    fun scaleBarIsARoundLengthThatFitsTheLimit() {
        val (metres, dp) = scaleBar(view, maxDp = 96f)
        assertThat(dp).isAtMost(96f)
        assertThat(listOf(1, 2, 5)).contains(metres.toString().first().digitToInt())
        assertThat(metres.toString().drop(1).all { it == '0' }).isTrue()
    }

    @Test
    fun pinchNeedsAHalfStepBeforeTheZoomChanges() {
        assertThat(zoomAfterPinch(14, 1f, 1.2f).first).isEqualTo(14)
        val (zoom, rest) = zoomAfterPinch(14, 1.2f, 1.3f)
        assertThat(zoom).isEqualTo(15)
        assertThat(rest).isWithin(0.001f).of(1.2f * 1.3f / 2f)
    }

    @Test
    fun pinchOutZoomsOutAndTheLevelsStayInRange() {
        assertThat(zoomAfterPinch(14, 1f, 0.5f).first).isEqualTo(13)
        assertThat(zoomAfterPinch(MapZoom.MAX, 1f, 8f).first).isEqualTo(MapZoom.MAX)
        assertThat(zoomAfterPinch(MapZoom.MIN, 1f, 0.05f).first).isEqualTo(MapZoom.MIN)
    }

    @Test
    fun sameViewComparesTheCentreAndTheZoom() {
        assertThat(camera.sameView(camera.copy())).isTrue()
        assertThat(camera.sameView(camera.copy(zoom = 16))).isFalse()
        assertThat(camera.sameView(camera.copy(lat = 12.9001))).isFalse()
    }

    @Test
    fun polygonTestUsesTheEvenOddRule() {
        val square = listOf(Offset(0f, 0f), Offset(10f, 0f), Offset(10f, 10f), Offset(0f, 10f))
        assertThat(insidePolygon(square, 5f, 5f)).isTrue()
        assertThat(insidePolygon(square, 11f, 5f)).isFalse()
        assertThat(insidePolygon(square, 5f, -1f)).isFalse()
    }
}
