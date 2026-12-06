package dev.nightjar.mast.ui.map.ui

import androidx.compose.ui.geometry.Offset
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.fakes.RedesignSeed
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.protect.CellPinShape
import dev.nightjar.mast.ui.map.vm.MapCell
import nightjar.contract.v1.NetType
import org.junit.Test

class MapOverlayRulesTest {
    private fun point(atMs: Long, net: NetType, encrypted: Boolean? = true) =
        PathPoint(atMs, 12.9, 77.6, net, encrypted)

    private fun project(p: PathPoint) = Offset((p.atMs / 1000).toFloat(), 0f)

    @Test
    fun aRunEndsWhereTheNetworkChangesAndTheLineStaysWhole() {
        val path = listOf(
            point(0, NetType.NET_TYPE_LTE),
            point(60_000, NetType.NET_TYPE_LTE),
            point(120_000, NetType.NET_TYPE_NR_SA),
            point(180_000, NetType.NET_TYPE_NR_SA),
        )
        val runs = pathRuns(path, ::project)
        assertThat(runs).hasSize(2)
        assertThat(runs[0].net).isEqualTo(ChartNetworkType.FourG)
        assertThat(runs[1].net).isEqualTo(ChartNetworkType.FiveG)
        // The second run starts at the last point of the first one.
        assertThat(runs[1].points.first()).isEqualTo(runs[0].points.last())
    }

    @Test
    fun aGapOfMoreThanFifteenMinutesBreaksTheLine() {
        val path = listOf(
            point(0, NetType.NET_TYPE_LTE),
            point(60_000, NetType.NET_TYPE_LTE),
            point(60_000 + 16 * 60_000L, NetType.NET_TYPE_LTE),
            point(60_000 + 17 * 60_000L, NetType.NET_TYPE_LTE),
        )
        val runs = pathRuns(path, ::project)
        assertThat(runs).hasSize(2)
        assertThat(runs[1].points.first()).isNotEqualTo(runs[0].points.last())
    }

    @Test
    fun theCipherStateStartsANewRun() {
        val path = listOf(
            point(0, NetType.NET_TYPE_LTE, true),
            point(60_000, NetType.NET_TYPE_LTE, true),
            point(120_000, NetType.NET_TYPE_LTE, false),
            point(180_000, NetType.NET_TYPE_LTE, false),
        )
        val runs = pathRuns(path, ::project)
        assertThat(runs.map { it.encrypted }).containsExactly(true, false).inOrder()
    }

    @Test
    fun aSinglePointOrNoPointDrawsNothing() {
        assertThat(pathRuns(emptyList(), ::project)).isEmpty()
        assertThat(pathRuns(listOf(point(0, NetType.NET_TYPE_LTE)), ::project)).isEmpty()
    }

    @Test
    fun theDominantNetworkAddsTheTimeOfAllSims() {
        val hex = RedesignSeed.hexCell(
            1L,
            12.9,
            77.6,
            listOf(
                NetTypeTime(NetType.NET_TYPE_LTE, 40 * 60_000L, SimSlot(0)),
                NetTypeTime(NetType.NET_TYPE_NR_SA, 30 * 60_000L, SimSlot(0)),
                NetTypeTime(NetType.NET_TYPE_NR_SA, 30 * 60_000L, SimSlot(1)),
            ),
        )
        assertThat(dominantNet(hex)).isEqualTo(ChartNetworkType.FiveG)
    }

    @Test
    fun aHexWithNoTimeHasNoDominantNetwork() {
        val hex: HexCell = RedesignSeed.hexCell(2L, 12.9, 77.6, emptyList())
        assertThat(dominantNet(hex)).isNull()
    }

    @Test
    fun hexUnderTheFingerIsTheOneThatHoldsThePoint() {
        val hex = RedesignSeed.hexCell(3L, 12.9, 77.6, listOf(NetTypeTime(NetType.NET_TYPE_LTE, 60_000L)))
        val view = MapViewport(ViewCamera(12.9, 77.6, 15), 400f, 800f)
        val centre = view.offset(MapPosition(12.9, 77.6))
        assertThat(hexAt(listOf(hex), view, centre.x, centre.y)).isEqualTo(hex)
        assertThat(hexAt(listOf(hex), view, 5f, 5f)).isNull()
    }

    @Test
    fun onlyAnUntrustedCellIsTheDiamond() {
        fun shape(state: TowerState?) =
            MapCell("lte:001-01:1:1", 1, null, NetType.NET_TYPE_LTE, null, null, null, false, state = state).pinShape()
        assertThat(shape(TowerState.UNTRUSTED)).isEqualTo(CellPinShape.Untrusted)
        assertThat(shape(TowerState.NEW)).isEqualTo(CellPinShape.New)
        assertThat(shape(TowerState.KNOWN)).isEqualTo(CellPinShape.Known)
        assertThat(shape(null)).isEqualTo(CellPinShape.Known)
    }

    @Test
    fun theShapeFollowsTheTowerStateWhenThereIsOne() {
        fun shape(state: TowerState?) =
            MapCell("lte:001-01:1:1", 1, null, NetType.NET_TYPE_LTE, null, null, null, false, state = state).pinShape()
        assertThat(shape(TowerState.NEW)).isEqualTo(CellPinShape.New)
        assertThat(shape(TowerState.KNOWN)).isEqualTo(CellPinShape.Known)
        assertThat(shape(TowerState.SUSPECT)).isEqualTo(CellPinShape.Incident)
        assertThat(shape(TowerState.UNTRUSTED)).isEqualTo(CellPinShape.Untrusted)
        // No state: the known shape.
        assertThat(shape(null)).isEqualTo(CellPinShape.Known)
    }

    @Test
    fun digitsInTheSummaryAreBold() {
        val text = boldNumbers("7 days · 12 cells")
        assertThat(text.text).isEqualTo("7 days · 12 cells")
        assertThat(text.spanStyles.map { text.text.substring(it.start, it.end) }).containsExactly("7", "12").inOrder()
    }
}
