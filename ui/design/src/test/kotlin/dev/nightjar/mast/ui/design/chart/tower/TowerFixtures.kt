package dev.nightjar.mast.ui.design.chart.tower

import dev.nightjar.mast.ui.design.component.protect.TowerPinKind
import kotlin.math.cos

/**
 * Synthetic models for the tower charts. Every place sits near latitude 0, longitude 0 and names no real
 * street, so no fixture holds a real location. The map fixture puts the phone, the serving tower and
 * the new tower at the pixel places of the design Map screen (390 x 732 dp, 200 m = 43.5 dp).
 */
internal object TowerFixtures {
    /** Design map scale: 200 m on 43.5 dp. */
    const val METRES_PER_DP: Double = 4.6

    /** Metres per degree of latitude on the Web Mercator sphere, near the equator. */
    private const val METRES_PER_DEGREE = 111_320.0

    /** The point [eastDp] east and [northDp] north of the map centre, in design dp. */
    fun at(eastDp: Double, northDp: Double): GeoPoint {
        val latitude = northDp * METRES_PER_DP / METRES_PER_DEGREE
        val longitude = eastDp * METRES_PER_DP / (METRES_PER_DEGREE * cos(Math.toRadians(latitude)))
        return GeoPoint(latitude, longitude)
    }

    val camera = MapCamera(centre = GeoPoint(0.0, 0.0), metresPerDp = METRES_PER_DP)

    /** The phone at design (205, 238): 10 dp east and 128 dp north of the centre (195, 366). */
    val userPosition = at(10.0, 128.0)

    val user = MapUser(position = userPosition, accuracyMetres = 8.0, headingDegrees = 0.0, placeName = "Market Street")

    /** The serving tower with its tip at design (152.2, 290.9). */
    val homeTower = MapTower(at(-42.8, 75.1), TowerPinKind.Known, name = "Home tower", servingSims = setOf(1))

    /** The new tower with its tip at design (276.1, 175.5). */
    val newTower = MapTower(at(81.1, 190.5), TowerPinKind.New)

    val cells = listOf(
        SeenCell(at(-85.0, 152.6), used = true),
        SeenCell(at(-63.1, 48.6), used = false),
        SeenCell(at(39.5, 152.6), used = true),
        SeenCell(at(73.5, 141.4), used = true),
        SeenCell(at(-17.0, 78.6), used = false),
    )

    val map = TowerMapData(
        areaName = "Test Area",
        user = user,
        towers = listOf(homeTower, newTower),
        seenCells = cells,
    )

    /** The incident tower card: the new tower is linked to an alert and is the focus, with a timing ring. */
    val alertMap = TowerMapData(
        areaName = "Test Area",
        user = user,
        towers = listOf(
            homeTower,
            MapTower(at(81.1, 190.5), TowerPinKind.Alert, focus = true),
            MapTower(at(110.0, 128.0), TowerPinKind.New),
            MapTower(at(10.0, -172.0), TowerPinKind.New),
            MapTower(at(-150.0, 40.0), TowerPinKind.Known, name = "Station tower"),
        ),
        timingDistanceMetres = 2_200.0,
    )

    val noLocationMap = map.copy(user = null)

    /** The design trust check: 4 of 5 failed, only the band passed. */
    val trust = TrustStripData(
        mapOf(
            TrustStage.SeenBefore to TrustResult.Failed,
            TrustStage.Distance to TrustResult.Failed,
            TrustStage.Band to TrustResult.Passed,
            TrustStage.Neighbours to TrustResult.Failed,
            TrustStage.Encryption to TrustResult.Failed,
        ),
    )
}
