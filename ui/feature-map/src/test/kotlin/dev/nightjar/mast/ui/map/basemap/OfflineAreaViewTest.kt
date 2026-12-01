package dev.nightjar.mast.ui.map.basemap

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineAreaViewTest {

    // A circle of 55 km around 12.875, 40.5 and its bounding box.
    private val circle = OfflineCircle(12.875, 40.5, 55.0)
    private val circleArea = OfflineArea(
        id = 1, south = 12.38, west = 40.0, north = 13.37, east = 41.0, zooms = 0..14, circle = circle,
    )
    private val block = OfflineArea(id = 2, south = 13.30, west = 40.9, north = 13.40, east = 41.05, zooms = 10..12)

    @Test
    fun aCircleAreaHoldsItsCircleAndNotTheCornersOfItsBox() {
        assertTrue(circleArea.contains(12.875, 40.5))
        assertTrue(circleArea.contains(13.3, 40.5))
        assertFalse(circleArea.contains(13.36, 40.99))
    }

    @Test
    fun aViewThatOnlyHoldsACornerOfTheBoxIsNotInTheCircle() {
        val corner = VisibleBounds(13.34, 40.95, 13.37, 41.0)
        assertFalse(circleArea.intersects(corner))
    }

    @Test
    fun aViewThatReachesIntoTheCircleFromOutsideIsInIt() {
        val reaching = VisibleBounds(12.8, 40.9, 12.9, 41.2)
        assertTrue(circleArea.intersects(reaching))
        assertFalse(circleArea.intersects(VisibleBounds(20.0, 40.0, 20.1, 40.1)))
    }

    @Test
    fun aPlainAreaIsInAnyViewThatOverlapsItsBox() {
        assertTrue(block.intersects(VisibleBounds(13.0, 40.0, 13.31, 40.91)))
        assertFalse(block.intersects(VisibleBounds(13.0, 40.0, 13.2, 40.5)))
    }

    @Test
    fun theMapDrawsWhereAnyAreaReachesIntoTheViewAtTheTileZoom() {
        val areas = listOf(circleArea, block)

        // The centre is off the circle, but the view reaches into it.
        assertEquals(1L, BaseMapRules.coveringView(areas, VisibleBounds(12.8, 40.9, 12.9, 41.2), zoom = 13)?.id)
        // A block next to the circle is the newest area that the view touches.
        assertEquals(2L, BaseMapRules.coveringView(areas, VisibleBounds(13.31, 40.92, 13.35, 41.0), zoom = 13)?.id)
        // The block has no tile below zoom 10, so the circle is not drawn over a view outside it.
        assertNull(BaseMapRules.coveringView(listOf(block), VisibleBounds(13.31, 40.92, 13.35, 41.0), zoom = 5))
        assertNull(BaseMapRules.coveringView(areas, VisibleBounds(30.0, 10.0, 30.1, 10.1), zoom = 13))
    }
}
