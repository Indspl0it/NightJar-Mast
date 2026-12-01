package dev.nightjar.mast.downloader.tiles.auto.plan

import dev.nightjar.mast.downloader.tiles.plan.CircleArea
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AreaPlannerTest {

    private val none = CoverageIndex(emptyList())
    private val fix = LocationFix(lat = 12.9, lon = 40.5, accuracyMeters = 25.0)

    private fun circleAround(lat: Double, lon: Double) =
        StoredArea(CircleArea.boundsAround(lat, lon), CircleArea.ZOOMS)

    @Test
    fun aPositionOutsideEveryAreaPlansTheCircleAroundIt() {
        val decision = assertIs<PlaceDecision.Fetch>(GpsAreaPlanner.decide(fix, none))

        val box = decision.parts.first().box
        assertTrue(CircleArea.contains(box, fix.lat, fix.lon))
        assertEquals(CircleArea.ZOOMS, decision.parts.flatMap { it.zooms.toList() }.toSortedSet().let { it.first()..it.last() })
    }

    @Test
    fun aPositionInsideAStoredCircleNeedsNothing() {
        val coverage = CoverageIndex(listOf(circleAround(12.9, 40.5)))

        assertEquals(PlaceDecision.Covered, GpsAreaPlanner.decide(fix.copy(lat = 13.2, lon = 40.7), coverage))
    }

    @Test
    fun aPositionInTheCornerOfTheBoundingBoxButOutsideTheCircleIsNotCovered() {
        val area = circleAround(12.9, 40.5)
        val coverage = CoverageIndex(listOf(area))
        val corner = LocationFix(area.box.north - 0.05, area.box.east - 0.05, 10.0)

        assertIs<PlaceDecision.Fetch>(GpsAreaPlanner.decide(corner, coverage))
    }

    @Test
    fun aCircleThatDoesNotReachTheTopZoomDoesNotCoverThePosition() {
        val lowOnly = StoredArea(CircleArea.boundsAround(12.9, 40.5), 0..10)

        assertIs<PlaceDecision.Fetch>(GpsAreaPlanner.decide(fix, CoverageIndex(listOf(lowOnly))))
    }

    @Test
    fun aPositionWithAnUnknownOrPoorAccuracyIsIgnored() {
        assertEquals(PlaceDecision.Ignored, GpsAreaPlanner.decide(fix.copy(accuracyMeters = 2_500.0), none))
        assertEquals(PlaceDecision.Ignored, GpsAreaPlanner.decide(fix.copy(accuracyMeters = Double.POSITIVE_INFINITY), none))
        assertEquals(PlaceDecision.Ignored, GpsAreaPlanner.decide(fix.copy(accuracyMeters = Double.NaN), none))
        assertEquals(PlaceDecision.Ignored, GpsAreaPlanner.decide(fix.copy(lat = 91.0), none))
        assertEquals(PlaceDecision.Ignored, GpsAreaPlanner.decide(fix.copy(lon = Double.NaN), none))
    }

    @Test
    fun aMockPositionWithZeroAccuracyIsAccepted() {
        assertIs<PlaceDecision.Fetch>(GpsAreaPlanner.decide(fix.copy(accuracyMeters = 0.0), none))
    }

    @Test
    fun theAreaOnScreenPlansOneBlockWithTheLowerZooms() {
        val area = VisibleArea(south = 40.0, west = 8.0, north = 40.05, east = 8.05, zoom = 12)

        val decision = assertIs<VisibleDecision.Fetch>(VisibleAreaPlanner.decide(area, none))

        assertEquals(10..12, decision.zooms)
        assertTrue(decision.box.contains(40.025, 8.025))
    }

    @Test
    fun theZoomIsCappedAtTheTopZoomOfTheSource() {
        val area = VisibleArea(south = 40.0, west = 8.0, north = 40.001, east = 8.001, zoom = 18)

        val decision = assertIs<VisibleDecision.Fetch>(VisibleAreaPlanner.decide(area, none))

        assertEquals(12..14, decision.zooms)
    }

    @Test
    fun anAreaInsideAStoredCircleIsCovered() {
        val coverage = CoverageIndex(listOf(circleAround(12.9, 40.5)))
        val area = VisibleArea(south = 12.85, west = 40.45, north = 12.9, east = 40.5, zoom = 14)

        assertEquals(VisibleDecision.Covered, VisibleAreaPlanner.decide(area, coverage))
    }

    @Test
    fun anAreaThatReachesOutOfAStoredCirclePlansTheMissingPart() {
        val coverage = CoverageIndex(listOf(circleAround(12.9, 40.5)))
        val edge = CircleArea.boundsAround(12.9, 40.5).east
        val area = VisibleArea(south = 12.85, west = edge - 0.01, north = 12.9, east = edge + 0.1, zoom = 13)

        assertIs<VisibleDecision.Fetch>(VisibleAreaPlanner.decide(area, coverage))
    }

    @Test
    fun anAreaThatIsTooLargeOrNotValidIsIgnored() {
        assertEquals(
            VisibleDecision.Ignored,
            VisibleAreaPlanner.decide(VisibleArea(0.0, 0.0, 20.0, 20.0, 14), none),
        )
        assertEquals(
            VisibleDecision.Ignored,
            VisibleAreaPlanner.decide(VisibleArea(10.0, 0.0, 5.0, 1.0, 10), none),
        )
        assertEquals(
            VisibleDecision.Ignored,
            VisibleAreaPlanner.decide(VisibleArea(Double.NaN, 0.0, 5.0, 1.0, 10), none),
        )
    }
}
