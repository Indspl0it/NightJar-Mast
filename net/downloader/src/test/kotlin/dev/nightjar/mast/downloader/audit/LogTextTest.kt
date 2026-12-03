package dev.nightjar.mast.downloader.audit

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogTextTest {

    @Test
    fun regionIdIsKeptAsIs() {
        assertEquals("in-karnataka", LogText.regionId("in-karnataka", emptyList()))
        assertNull(LogText.regionId(null, emptyList()))
    }

    @Test
    fun regionIdIsMaskedWhenItHoldsAKnownValueAndCutAtTheLimit() {
        assertEquals(LogText.MASK, LogText.regionId("12345678", listOf("12345678")))
        assertEquals(LogText.MAX_REGION_ID, LogText.regionId("a".repeat(200), emptyList())?.length)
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
        val url = "https://$REGION_HOST/a/$encoded/b?n$encoded=1".toHttpUrl()
        val out = LogText.loggedPath(url, emptyList())
        assertEquals("/a/${LogText.MASK}/b?n${LogText.MASK}=${LogText.MASK}", out)
    }

    @Test
    fun loggedPathReplacesControlCharacters() {
        assertEquals("/a?b", LogText.loggedPath("https://$REGION_HOST/a%0Ab".toHttpUrl(), emptyList()))
    }

    @Test
    fun loggedPathForAPathQueryOrLeakBlockIsOnlyTheMask() {
        val url = "https://$REGION_HOST/tiles/4/11/7.pbf?lang=en".toHttpUrl()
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
            LogText.loggedPath("https://$REGION_HOST/tiles/4/11/7.pbf".toHttpUrl(), emptyList()),
        )
    }

    @Test
    fun loggedPathIsBoundedEvenWithManyQueryKeys() {
        val query = (1..500).joinToString("&") { "k$it=v" }
        val url = "https://$REGION_HOST/tiles/4/11/7.pbf?$query".toHttpUrl()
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
