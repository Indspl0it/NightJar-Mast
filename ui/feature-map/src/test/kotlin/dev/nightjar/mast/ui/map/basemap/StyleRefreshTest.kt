package dev.nightjar.mast.ui.map.basemap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StyleRefreshTest {

    /** The compact JSON that the style builder writes: two box sources, one still downloading. */
    private fun style(revision: Long?, extra: String = "", urlOne: String = "mbtiles:///data/box-1.mbtiles"): String {
        val metadata = if (revision == null) "" else
            ",\"metadata\":{\"keep\":\"yes\",\"${StyleRefresh.REVISIONS_KEY}\":{\"base-box1\":$revision}}"
        return "{\"version\":8,\"sources\":{\"base-box0\":{\"type\":\"vector\",\"url\":\"mbtiles:///data/box-0.mbtiles\"}," +
            "\"base-box1\":{\"type\":\"vector\",\"url\":\"$urlOne\"}},\"layers\":[{\"id\":\"w\"$extra}]$metadata}"
    }

    @Test
    fun theSameStyleChangesNothing() {
        assertEquals(StyleChange.None, StyleRefresh.diff(style(50), style(50)))
    }

    @Test
    fun noAppliedStyleLoadsTheWholeStyle() {
        assertEquals(StyleChange.Full, StyleRefresh.diff(null, style(50)))
    }

    @Test
    fun aNewTileRevisionReloadsOnlyTheSourceOfThatBox() {
        val change = StyleRefresh.diff(style(50), style(100))

        val sources = change as StyleChange.Sources
        assertEquals(listOf(SourceUpdate("base-box1", "mbtiles:///data/box-1.mbtiles")), sources.updates)
    }

    @Test
    fun aRealStyleChangeLoadsTheWholeStyleEvenWithANewRevision() {
        assertEquals(StyleChange.Full, StyleRefresh.diff(style(50), style(100, extra = ",\"type\":\"fill\"")))
        assertEquals(StyleChange.Full, StyleRefresh.diff(style(50), style(50, urlOne = "mbtiles:///data/box-9.mbtiles")))
    }

    @Test
    fun aBoxThatLeavesOrJoinsTheRevisionListLoadsTheWholeStyle() {
        assertEquals(StyleChange.Full, StyleRefresh.diff(style(50), style(null)))
        assertEquals(StyleChange.Full, StyleRefresh.diff(style(null), style(50)))
    }

    @Test
    fun readsTheRevisionsAndKeepsTheRestOfTheMetadata() {
        assertEquals(mapOf("base-box1" to 150L), StyleRefresh.revisionsOf(style(150)))
        assertTrue(StyleRefresh.withoutRevisions(style(150)).contains("\"keep\":\"yes\""))
        assertEquals(StyleRefresh.withoutRevisions(style(50)), StyleRefresh.withoutRevisions(style(150)))
    }

    @Test
    fun theNudgedUrlsNameTheSameFileAndDifferFromEachOther() {
        val plain = "mbtiles:///data/box-1.mbtiles"

        val odd = StyleRefresh.nudged(plain, odd = true)
        val even = StyleRefresh.nudged(odd, odd = false)

        assertEquals("mbtiles:////data/box-1.mbtiles", odd)
        assertEquals(plain, even)
        assertEquals(plain, StyleRefresh.nudged(plain, odd = false))
        assertEquals(odd, StyleRefresh.nudged(odd, odd = true))
    }
}
