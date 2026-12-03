package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.PositionSource
import kotlin.math.abs
import nightjar.contract.v1.NetType
import org.junit.Test

class CellPlacementTest {
    private val key = "lte:001-01:1234:50117"

    private fun distanceM(a: PlacedCell, lat: Double, lon: Double): Double {
        val r = 6_371_008.8
        val p1 = Math.toRadians(lat)
        val p2 = Math.toRadians(a.lat)
        val dl = Math.toRadians(a.lon - lon)
        val h = Math.sin((p2 - p1) / 2).let { it * it } + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2).let { it * it }
        return 2 * r * Math.asin(Math.sqrt(h))
    }

    @Test
    fun databasePositionWinsAndKeepsItsRange() {
        val placed = CellPlacement.place(
            CellPlacement.Input(key, NetType.NET_TYPE_LTE, 18.52, 73.85, 800, anchorLat = 18.0, anchorLon = 73.0),
        )!!
        assertThat(placed.source).isEqualTo(PositionSource.DATABASE)
        assertThat(placed.lat).isEqualTo(18.52)
        assertThat(placed.uncertaintyM).isEqualTo(800)
    }

    @Test
    fun noFixAndNoDatabaseGivesNoPosition() {
        assertThat(CellPlacement.place(CellPlacement.Input(key, NetType.NET_TYPE_LTE))).isNull()
    }

    @Test
    fun cellIsNeverDrawnAtTheFix() {
        val placed = CellPlacement.place(CellPlacement.Input(key, NetType.NET_TYPE_LTE, anchorLat = 18.5, anchorLon = 73.8))!!
        assertThat(distanceM(placed, 18.5, 73.8)).isGreaterThan(250.0)
    }

    @Test
    fun defaultIsOneKilometreAndStable() {
        val input = CellPlacement.Input(key, NetType.NET_TYPE_UMTS, anchorLat = 18.5, anchorLon = 73.8)
        val a = CellPlacement.place(input)!!
        val b = CellPlacement.place(input)!!
        assertThat(a).isEqualTo(b)
        assertThat(a.source).isEqualTo(PositionSource.DEFAULT)
        assertThat(abs(distanceM(a, 18.5, 73.8) - 1000.0)).isLessThan(5.0)
    }

    @Test
    fun differentKeysUseDifferentBearings() {
        val bearings = (1..20).map { CellPlacement.bearingDeg("lte:001-01:1:$it") }.toSet()
        assertThat(bearings.size).isGreaterThan(10)
        assertThat(bearings.all { it in 0.0..359.0 }).isTrue()
    }

    @Test
    fun timingAdvanceBeatsSignal() {
        val placed = CellPlacement.place(
            CellPlacement.Input(key, NetType.NET_TYPE_LTE, anchorLat = 18.5, anchorLon = 73.8, timingAdvance = 20, signalDbm = -90.0),
        )!!
        assertThat(placed.source).isEqualTo(PositionSource.TIMING)
        assertThat(abs(distanceM(placed, 18.5, 73.8) - 1562.4)).isLessThan(10.0)
        assertThat(placed.uncertaintyM).isEqualTo(1562)
    }

    @Test
    fun timingAdvanceIsClampedAndIgnoredWhenNotReported() {
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_LTE, 1)).isEqualTo(300)
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_LTE, 1000)).isEqualTo(5000)
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_LTE, 2147483647)).isNull()
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_GSM, 2)).isEqualTo(1107)
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_GSM, 64)).isNull()
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_NR_SA, 4)).isEqualTo(600)
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_NR_SA, 1)).isEqualTo(300)
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_NR_NSA, 1282)).isNull()
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_UMTS, 5)).isNull()
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_LTE, -1)).isNull()
        assertThat(CellPlacement.timingDistanceM(NetType.NET_TYPE_LTE, null)).isNull()
    }

    @Test
    fun rawTimingDistanceKeepsTheUnitOfEachNetworkTypeAndIsNotClamped() {
        // LTE steps are 78.12 m, GSM steps 553.5 m, 5G microseconds 149.9 m.
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_LTE, 1)).isEqualTo(78)
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_LTE, 0)).isEqualTo(0)
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_LTE, 100)).isEqualTo(7812)
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_GSM, 3)).isEqualTo(1661)
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_NR_SA, 2)).isEqualTo(300)
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_NR_NSA, 10)).isEqualTo(1499)
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_NR_SA, 0)).isEqualTo(0)
    }

    @Test
    fun rawTimingDistanceIsNullForAnUnknownNetworkTypeOrANotReportedValue() {
        assertThat(CellPlacement.rawTimingDistanceM(null, 5)).isNull()
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_UNSPECIFIED, 5)).isNull()
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_UMTS, 5)).isNull()
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_LTE, 1282)).isNull()
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_NR_SA, Int.MAX_VALUE)).isNull()
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_GSM, 64)).isNull()
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_NR_SA, -1)).isNull()
        assertThat(CellPlacement.rawTimingDistanceM(NetType.NET_TYPE_NR_SA, null)).isNull()
    }

    @Test
    fun fiveGTimingPlacesTheCellFromTheTiming() {
        val placed = CellPlacement.place(
            CellPlacement.Input(key, NetType.NET_TYPE_NR_SA, anchorLat = 18.5, anchorLon = 73.8, timingAdvance = 10, signalDbm = -90.0),
        )!!
        assertThat(placed.source).isEqualTo(PositionSource.TIMING)
        assertThat(placed.uncertaintyM).isEqualTo(1499)
    }

    @Test
    fun distanceBetweenTwoPositionsIsTheGreatCircleDistance() {
        // One degree of latitude is about 111.2 km.
        assertThat(CellPlacement.distanceM(10.0, 20.0, 11.0, 20.0)).isWithin(300.0).of(111_195.0)
        assertThat(CellPlacement.distanceM(10.0, 20.0, 10.0, 20.0)).isEqualTo(0.0)
    }

    @Test
    fun signalEstimateIsClampedToTheRange() {
        assertThat(CellPlacement.signalDistanceM(-40.0)).isEqualTo(300)
        assertThat(CellPlacement.signalDistanceM(-140.0)).isEqualTo(5000)
        val mid = CellPlacement.signalDistanceM(-100.0)!!
        assertThat(mid).isIn(300..5000)
        assertThat(CellPlacement.signalDistanceM(-90.0)!!).isLessThan(mid)
        assertThat(CellPlacement.signalDistanceM(null)).isNull()
        assertThat(CellPlacement.signalDistanceM(Double.NaN)).isNull()
        assertThat(CellPlacement.signalDistanceM(0.0)).isNull()
        assertThat(CellPlacement.signalDistanceM(Int.MAX_VALUE.toDouble())).isNull()
    }

    @Test
    fun signalUsedWhenNoTiming() {
        val placed = CellPlacement.place(
            CellPlacement.Input(key, NetType.NET_TYPE_NR_SA, anchorLat = 18.5, anchorLon = 73.8, signalDbm = -105.0),
        )!!
        assertThat(placed.source).isEqualTo(PositionSource.SIGNAL)
    }

    @Test
    fun longitudeWrapsAcrossTheDateLine() {
        val placed = CellPlacement.place(
            CellPlacement.Input(key, NetType.NET_TYPE_UMTS, anchorLat = 0.0, anchorLon = 179.999),
        )!!
        assertThat(placed.lon).isAtLeast(-180.0)
        assertThat(placed.lon).isAtMost(180.0)
    }
}
