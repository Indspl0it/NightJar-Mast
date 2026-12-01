package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.downloader.model.GridBox
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogTextTest {

    @Test
    fun regionBoxIsTheGridBoxEdgesInWestSouthEastNorthOrder() {
        assertEquals("-180.0000,82.6763,-157.5000,85.0511", LogText.regionBox(GridBox(0, 0)))
        assertEquals("67.5000,0.0000,90.0000,21.9430", LogText.regionBox(GridBox(7, 11)))
        assertEquals("157.5000,-85.0511,180.0000,-82.6763", LogText.regionBox(GridBox(15, 15)))
    }

    @Test
    fun regionBoxOutsideTheGridIsAbsent() {
        assertNull(LogText.regionBox(GridBox(16, 0)))
        assertNull(LogText.regionBox(GridBox(0, -1)))
        assertNull(LogText.regionBox(null))
    }

    @Test
    fun redactMasksLongDigitRunsCoordinatesAndKnownValues() {
        assertEquals("a${LogText.MASK}b", LogText.redact("a${TEST_IMSI}b", emptyList(), 100))
        assertEquals("x=${LogText.MASK}", LogText.redact("x=13.37160", emptyList(), 100))
        assertEquals("p-${LogText.MASK}-q", LogText.redact("p-SeCrEtVaL-q", listOf("secretval"), 100))
    }

    @Test
    fun redactKeepsTemplateValues() {
        assertEquals("/tiles/16/46811/29870.pbf", LogText.redact("/tiles/16/46811/29870.pbf", emptyList(), 100))
        assertEquals("/planet/latest/14/8123/5230.pbf", LogText.redact("/planet/latest/14/8123/5230.pbf", emptyList(), 100))
    }

    @Test
    fun redactIgnoresKnownValuesTooShortToMatchSafely() {
        assertEquals("/tiles/4/11/7.pbf", LogText.redact("/tiles/4/11/7.pbf", listOf("11", ""), 100))
    }

    @Test
    fun redactTruncatesAfterMaskingAndMarksTheCut() {
        val long = "/" + "a".repeat(600)
        val out = LogText.redact(long, emptyList(), 64)
        assertEquals(64, out.length)
        assertTrue(out.endsWith("…"))
    }

    @Test
    fun truncationNeverSplitsASurrogatePair() {
        val text = "ab😀cd"
        assertEquals("ab…", LogText.truncate(text, 4))
        assertEquals(text, LogText.truncate(text, 6))
    }

    @Test
    fun loggedPathMasksEveryQueryValue() {
        val url = "https://$SECOND_HOST/second/4/11/7.pbf?token=abc&lang=en&flag".toHttpUrl()
        assertEquals(
            "/second/4/11/7.pbf?token=${LogText.MASK}&lang=${LogText.MASK}&flag=${LogText.MASK}",
            LogText.loggedPath(url, emptyList()),
        )
    }

    @Test
    fun loggedPathMasksAPercentEncodedIdentifierAfterDecoding() {
        val encoded = TEST_IMSI.map { "%3" + it }.joinToString("")
        val url = "https://$TILE_HOST/a/$encoded/b?n$encoded=1".toHttpUrl()
        val out = LogText.loggedPath(url, emptyList())
        assertEquals("/a/${LogText.MASK}/b?n${LogText.MASK}=${LogText.MASK}", out)
    }

    @Test
    fun loggedPathReplacesControlCharacters() {
        assertEquals("/a?b", LogText.loggedPath("https://$TILE_HOST/a%0Ab".toHttpUrl(), emptyList()))
    }

    @Test
    fun loggedPathForAPathQueryOrLeakBlockIsOnlyTheMask() {
        val url = "https://$TILE_HOST/tiles/4/11/7.pbf?lang=en".toHttpUrl()
        for (reason in listOf(
            BlockReason.PathNotAllowed.dbValue,
            BlockReason.QueryNotAllowed.dbValue,
            BlockReason.LeakScannerFailed.dbValue,
            BlockReason.AuditFailed.dbValue,
            BlockReason.leak("any_code"),
        )) {
            assertEquals(LogText.MASK, LogText.loggedPathFor(url, emptyList(), reason))
        }
        assertEquals(
            "/tiles/4/11/7.pbf?lang=${LogText.MASK}",
            LogText.loggedPathFor(url, emptyList(), BlockReason.HostNotAllowed.dbValue),
        )
        assertEquals("/tiles/4/11/7.pbf?lang=${LogText.MASK}", LogText.loggedPathFor(url, emptyList(), null))
    }

    @Test
    fun loggedPathWithoutQueryIsThePathOnly() {
        assertEquals(
            "/tiles/4/11/7.pbf",
            LogText.loggedPath("https://$TILE_HOST/tiles/4/11/7.pbf".toHttpUrl(), emptyList()),
        )
    }

    @Test
    fun loggedPathIsBoundedEvenWithManyQueryKeys() {
        val query = (1..500).joinToString("&") { "k$it=v" }
        val url = "https://$TILE_HOST/tiles/4/11/7.pbf?$query".toHttpUrl()
        val out = LogText.loggedPath(url, emptyList())
        assertTrue(out.length <= LogText.MAX_PATH)
        assertTrue(out.endsWith("…"))
    }

    @Test
    fun methodIsKeptAsSentAndBounded() {
        assertEquals("GET", LogText.method("GET"))
        assertEquals("u${LogText.MASK}", LogText.method("u$TEST_IMSI"))
        assertEquals(LogText.MAX_METHOD, LogText.method("X".repeat(100)).length)
    }
}
