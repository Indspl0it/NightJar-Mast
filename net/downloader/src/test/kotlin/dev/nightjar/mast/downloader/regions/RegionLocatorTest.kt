package dev.nightjar.mast.downloader.regions

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RegionLocatorTest {

    // Synthetic boxes in open country. "wide" holds "small" completely, so a point in both is in two outlines.
    private val wide = TestManifests.region("wide", listOf(0.0, 0.0, 10.0, 10.0))
    private val small = TestManifests.region("small", listOf(4.0, 4.0, 6.0, 6.0))
    private val far = TestManifests.region("far", listOf(40.0, 40.0, 41.0, 41.0))

    // An L-shaped outline: its box holds the point (28, 28) but its outline does not.
    private val ell = """
        {"schema":1,"build":"1","regions":[${TestManifests.regionJson(
        TestManifests.region("ell", listOf(20.0, 20.0, 30.0, 30.0)),
        mapOf("polygon" to "[[[20,20],[30,20],[30,24],[24,24],[24,30],[20,30],[20,20]]]"),
    )}]}
    """.trimIndent()

    private fun locator(vararg regions: TestRegion): RegionLocator {
        val (bytes, signature) = TestManifests.signed(TestManifests.manifestJson(regions.toList()))
        val manifest = assertIs<ManifestResult.Valid>(
            RegionManifest.parse(bytes, signature, TestManifests.keyPair.public),
        ).manifest
        return RegionLocator(manifest)
    }

    private fun fix(lat: Double, lon: Double, accuracy: Double = 10.0) = RegionFix(lat, lon, accuracy)

    @Test
    fun aPositionInsideAnOutlineGivesThatRegion() {
        val found = assertIs<LocatedRegion.Inside>(locator(wide, far).locate(fix(5.0, 2.0)))
        assertEquals("wide", found.region.id)
        assertEquals("far", assertIs<LocatedRegion.Inside>(locator(wide, far).locate(fix(40.5, 40.5))).region.id)
    }

    @Test
    fun inTwoOutlinesTheSmallerRegionWinsAndTheOrderOfTheListDoesNotMatter() {
        assertEquals("small", assertIs<LocatedRegion.Inside>(locator(wide, small).locate(fix(5.0, 5.0))).region.id)
        assertEquals("small", assertIs<LocatedRegion.Inside>(locator(small, wide).locate(fix(5.0, 5.0))).region.id)
        assertEquals("wide", assertIs<LocatedRegion.Inside>(locator(small, wide).locate(fix(1.0, 1.0))).region.id)
    }

    @Test
    fun aPositionInTheBoxButOutsideTheOutlineIsNotInside() {
        val (bytes, signature) = TestManifests.signed(ell)
        val manifest = assertIs<ManifestResult.Valid>(RegionManifest.parse(bytes, signature, TestManifests.keyPair.public)).manifest
        val located = RegionLocator(manifest)
        // (28, 28) lies in the cut-out corner of the L, 4 degrees from the outline.
        assertEquals(LocatedRegion.None, located.locate(fix(28.0, 28.0)))
        assertIs<LocatedRegion.Inside>(located.locate(fix(22.0, 22.0)))
        assertIs<LocatedRegion.Inside>(located.locate(fix(27.0, 22.0)))
    }

    @Test
    fun aPositionWithin25KmOfAnOutlineGivesTheNearestRegionAndOneBeyondGivesNone() {
        // 0.2 degrees of latitude is about 22 km north of the box of "far".
        val near = assertIs<LocatedRegion.Near>(locator(far).locate(fix(41.2, 40.5)))
        assertEquals("far", near.region.id)
        assertTrue(near.distanceKm in 20.0..24.0, "distance ${near.distanceKm}")
        // 0.3 degrees is about 33 km.
        assertEquals(LocatedRegion.None, locator(far).locate(fix(41.3, 40.5)))
        // East of the box, where a degree of longitude is shorter: 0.3 degrees at 40.5 degrees north is about 25.3 km.
        assertEquals(LocatedRegion.None, locator(far).locate(fix(40.5, 41.31)))
        assertIs<LocatedRegion.Near>(locator(far).locate(fix(40.5, 41.25)))
    }

    @Test
    fun theNearestOfTwoRegionsWinsAtSea() {
        val a = TestManifests.region("a", listOf(0.0, 0.0, 1.0, 1.0))
        val b = TestManifests.region("b", listOf(1.3, 0.0, 2.0, 1.0))
        // 0.1 degrees from b, 0.2 from a: b is nearer.
        assertEquals("b", assertIs<LocatedRegion.Near>(locator(a, b).locate(fix(0.5, 1.2))).region.id)
        assertEquals("a", assertIs<LocatedRegion.Near>(locator(a, b).locate(fix(0.5, 1.1))).region.id)
    }

    @Test
    fun anAccuracyOverTwoKilometresIsIgnoredAndTwoKilometresIsUsed() {
        assertEquals(LocatedRegion.Ignored, locator(wide).locate(fix(5.0, 5.0, accuracy = 2_000.1)))
        assertIs<LocatedRegion.Inside>(locator(wide).locate(fix(5.0, 5.0, accuracy = 2_000.0)))
        assertIs<LocatedRegion.Inside>(locator(wide).locate(fix(5.0, 5.0, accuracy = 0.0)))
    }

    @Test
    fun aPositionThatIsNotAPositionIsIgnored() {
        val l = locator(wide)
        assertEquals(LocatedRegion.Ignored, l.locate(fix(Double.NaN, 5.0)))
        assertEquals(LocatedRegion.Ignored, l.locate(fix(5.0, Double.POSITIVE_INFINITY)))
        assertEquals(LocatedRegion.Ignored, l.locate(fix(91.0, 5.0)))
        assertEquals(LocatedRegion.Ignored, l.locate(fix(5.0, -181.0)))
        assertEquals(LocatedRegion.Ignored, l.locate(fix(5.0, 5.0, Double.NaN)))
        // An unknown accuracy is infinite: it is ignored, not trusted.
        assertEquals(LocatedRegion.Ignored, l.locate(fix(5.0, 5.0, Double.POSITIVE_INFINITY)))
    }

    @Test
    fun aPositionFarFromEveryRegionGivesNone() {
        assertEquals(LocatedRegion.None, locator(wide, far).locate(fix(-50.0, 100.0)))
    }

    @Test
    fun aPositionOnTheEdgeOfTheOutlineIsInsideOrNearNeverIgnored() {
        for ((lat, lon) in listOf(0.0 to 0.0, 10.0 to 10.0, 0.0 to 10.0, 10.0 to 0.0)) {
            val located = locator(wide).locate(fix(lat, lon))
            assertTrue(located is LocatedRegion.Inside || located is LocatedRegion.Near, "$lat,$lon gave $located")
        }
    }
}
