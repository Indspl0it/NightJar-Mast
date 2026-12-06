package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.audit.AuditHarness
import dev.nightjar.mast.downloader.audit.BlockReason
import dev.nightjar.mast.downloader.audit.RequestBlockedException
import dev.nightjar.mast.downloader.audit.SECOND_HOST
import dev.nightjar.mast.downloader.audit.taggedRequest
import dev.nightjar.mast.downloader.audit.testAllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.TileBoxJob
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SensitiveLeakScannerTest {

    private val box: TileBoxJob = requireNotNull(TileBoxJob.of(14, 100..101, 200..201))

    private fun scanner(
        set: SensitiveSet? = testSet(),
        jobs: ActiveJobs = ActiveJobs(tileBoxes = listOf(box)),
    ): SensitiveLeakScanner = SensitiveLeakScanner(
        values = { set },
        activeJobs = { jobs },
        allowList = testAllowList,
    )

    // ----- Tile boxes.

    @Test
    fun tileInsideAnActiveBoxPasses() {
        assertNull(scanner().scan(viewOf(tileUrl(14, 100, 200))))
        assertNull(scanner().scan(viewOf(tileUrl(14, 101, 201))))
    }

    @Test
    fun tileOutsideEveryActiveBoxIsBlocked() {
        val s = scanner()
        assertEquals(LeakKind.TileOutsideBox, s.scan(viewOf(tileUrl(14, 102, 200))))
        assertEquals(LeakKind.TileOutsideBox, s.scan(viewOf(tileUrl(14, 100, 199))))
        assertEquals(LeakKind.TileOutsideBox, s.scan(viewOf(tileUrl(13, 100, 200))))
        // A coordinate that does not fit in the grid or in a number.
        assertEquals(LeakKind.TileOutsideBox, s.scan(viewOf(tileUrl(14, 99_999_999, 200))))
        assertEquals(
            LeakKind.TileOutsideBox,
            s.scan(viewOf("https://tiles.nightjar-data.invalid/tiles/14/99999999999/200.pbf")),
        )
    }

    @Test
    fun withoutActiveJobsEveryTileIsBlocked() {
        val s = scanner(jobs = ActiveJobs.NONE)
        assertEquals(LeakKind.TileOutsideBox, s.scan(viewOf(tileUrl(14, 100, 200))))
        assertEquals("tile_outside_box", s.findLeak(viewOf(tileUrl(0, 0, 0)))?.code)
    }

    @Test
    fun tileNumbersEqualToASensitiveValueAreAllowedInsideTheBox() {
        val inside = requireNotNull(TileBoxJob.of(14, AREA_CODE.toInt()..AREA_CODE.toInt(), 200..200))
        val s = scanner(jobs = ActiveJobs(tileBoxes = listOf(inside)))
        assertNull(s.scan(viewOf(tileUrl(14, AREA_CODE.toInt(), 200))))
    }

    @Test
    fun requestThatIsNotATileIsNotCheckedAgainstTheBoxes() {
        assertNull(scanner(jobs = ActiveJobs.NONE).scan(viewOf("https://tiles.nightjar-data.invalid/readme.txt")))
    }

    // ----- Decimal and hexadecimal tokens.

    @Test
    fun cellIdentityIsMatchedOnDigitBoundaries() {
        val s = scanner()
        assertEquals(LeakKind.CellId, s.scan(viewOf(numberUrl("123456"))))
        assertEquals(LeakKind.CellId, s.scan(viewOf(numberUrl("0123456"))))
        assertEquals(LeakKind.CellId, s.scan(viewOf(numberUrl("12", query = "token=a123456b"))))
        // A longer run of digits is another number.
        assertNull(s.scan(viewOf(numberUrl("1234567"))))
        assertNull(s.scan(viewOf(numberUrl("9123456"))))
    }

    @Test
    fun hexadecimalFormsAreMatched() {
        val s = scanner()
        // 123456 is 1E240 in hexadecimal.
        assertEquals(LeakKind.CellId, s.scan(viewOf(numberUrl("12", query = "token=0x1E240"))))
        assertEquals(LeakKind.CellId, s.scan(viewOf(numberUrl("12", query = "token=01e240"))))
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=11e240"))))
    }

    @Test
    fun areaCodeIsMatchedInHeaders() {
        assertEquals(LeakKind.AreaCode, scanner().scan(viewOf(numberUrl("12"), "Range" to "bytes=4011-")))
        assertNull(scanner().scan(viewOf(numberUrl("12"), "Range" to "bytes=40110-")))
    }

    @Test
    fun physicalCellIdentityAndChannelOfOneCellAreMatchedAsAPair() {
        val s = scanner()
        assertEquals(LeakKind.PciArfcn, s.scan(viewOf(numberUrl("12", query = "token=271-1300"))))
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=271"))))
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=1300"))))
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=272-1300"))))
    }

    @Test
    fun pairWithTheSameNumberTwiceNeedsTwoTokens() {
        val s = scanner(set = testSet { addPciArfcn(500, 500) })
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=500"))))
        assertEquals(LeakKind.PciArfcn, s.scan(viewOf(numberUrl("12", query = "token=500-500"))))
    }

    @Test
    fun cellKeyIsMatchedAlsoWhenMoreTextFollows() {
        val s = scanner()
        assertEquals(LeakKind.CellKey, s.scan(viewOf(numberUrl("12", query = "token=lte%3A001-01%3A4011%3A123456"))))
        assertEquals(LeakKind.CellKey, s.scan(viewOf(numberUrl("12", query = "token=LTE:001-01:4011:123456:x"))))
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=lte:001-01:4012:9"))))
    }

    @Test
    fun deviceAndSimIdentifiersAreMatched() {
        val s = scanner()
        assertEquals(LeakKind.Imsi, s.scan(viewOf(numberUrl("12"), "Accept" to TEST_IMSI_VALUE)))
        val imsiHex = Tokens.hexForm(Tokens.normalize(TEST_IMSI_VALUE))
        assertEquals(LeakKind.Imsi, s.scan(viewOf(numberUrl("12", query = "token=$imsiHex"))))
        assertEquals(LeakKind.Imei, s.scan(viewOf(numberUrl("12", query = "token=$TEST_IMEI_VALUE"))))
        assertEquals(LeakKind.Iccid, s.scan(viewOf(numberUrl("12", query = "token=8900101000000000001"))))
        assertEquals(LeakKind.Msisdn, s.scan(viewOf(numberUrl("12", query = "token=15550000001"))))
    }

    @Test
    fun identifierKindWinsOverACellKindForTheSameToken() {
        val set = testSet { addNumber(Tokens.digitsOf(TEST_IMSI_VALUE), LeakKind.CellId) }
        assertEquals(LeakKind.Imsi, scanner(set = set).scan(viewOf(numberUrl("12", query = "token=$TEST_IMSI_VALUE"))))
    }

    @Test
    fun countryCodesAreAllowedTokens() {
        val set = testSet {
            allowCountryCode(404)
            addNumber("404", LeakKind.AreaCode)
            addNumber("777", LeakKind.CellId)
        }
        val s = scanner(set = set)
        assertNull(s.scan(viewOf(numberUrl("404"))))
        // A number that is not a country code stays sensitive.
        assertEquals(LeakKind.CellId, s.scan(viewOf(numberUrl("777"))))
    }

    @Test
    fun shortNumbersAreNotSensitiveTokens() {
        val set = testSet { addNumber("42", LeakKind.CellId) }
        assertNull(scanner(set = set).scan(viewOf(numberUrl("42"))))
    }

    // ----- Coordinates.

    @Test
    fun coordinatesOfRecentFixesAreMatchedAtOneTenthDegreeOrFiner() {
        val s = scanner()
        assertEquals(LeakKind.Location, s.scan(viewOf(numberUrl("12", query = "token=10.1"))))
        assertEquals(LeakKind.Location, s.scan(viewOf(numberUrl("12", query = "token=10.12"))))
        assertEquals(LeakKind.Location, s.scan(viewOf(numberUrl("12", query = "token=10.1230000000001"))))
        assertEquals(LeakKind.Location, s.scan(viewOf(numberUrl("12", query = "token=-30.5"))))
        assertEquals(LeakKind.Location, s.scan(viewOf(numberUrl("12", query = "token=30.46"))))
    }

    @Test
    fun coarseOrDistantNumbersAreNotCoordinates() {
        val s = scanner()
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=10"))))
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=10.4"))))
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=11.5"))))
        // A version label is not a coordinate.
        assertNull(s.scan(viewOf(numberUrl("12", query = "token=10.1.3"))))
    }

    // ----- Failures.

    @Test
    fun missingSnapshotThrows() {
        assertFailsWith<IllegalStateException> { scanner(set = null).scan(viewOf(numberUrl("12"))) }
    }

    @Test
    fun unreadableActiveJobsThrow() {
        val s = SensitiveLeakScanner(
            values = { testSet() },
            activeJobs = { error("scheduler is not ready") },
            allowList = testAllowList,
        )
        assertFailsWith<IllegalStateException> { s.scan(viewOf(numberUrl("12"))) }
    }

    @Test
    fun textThatIsTooLongIsBlocked() {
        val long = "a".repeat(Tokens.MAX_TEXT_LENGTH + 1)
        assertEquals(LeakKind.TextTooLong, scanner().scan(viewOf(numberUrl("12", query = "token=$long"))))
    }

    @Test
    fun cleanRequestsPass() {
        val s = scanner()
        assertNull(s.scan(viewOf(numberUrl("12"))))
        assertNull(s.scan(viewOf(numberUrl("12"), "Range" to "bytes=1024-", "Accept" to "*/*")))
    }

    // ----- Through the request auditor.

    @Test
    fun auditorBlocksALeakWithItsKind() {
        val h = AuditHarness(extraScanners = listOf(scanner()))
        val error = assertFailsWith<RequestBlockedException> {
            h.client.newCall(
                taggedRequest("https://$SECOND_HOST/second/14/100/200.pbf?token=123456", JobKind.TileBox).build(),
            ).execute().close()
        }
        assertEquals(BlockReason.leak("cell_id"), error.reason)
        assertTrue(h.network.reached.isEmpty())
        assertEquals("leak:cell_id", h.rows().single().blockedReason)
    }

    @Test
    fun auditorBlocksEveryRequestWithoutASnapshot() {
        val h = AuditHarness(extraScanners = listOf(scanner(set = null)))
        val error = assertFailsWith<RequestBlockedException> {
            h.client.newCall(taggedRequest(tileUrl(14, 100, 200)).build()).execute().close()
        }
        assertEquals(BlockReason.LeakScannerFailed.dbValue, error.reason)
        assertTrue(h.network.reached.isEmpty())
    }

    @Test
    fun auditorSendsACleanTileInsideTheBox() {
        val h = AuditHarness(extraScanners = listOf(scanner()))
        h.client.newCall(taggedRequest(tileUrl(14, 100, 200)).build()).execute().use { it.body.string() }
        assertEquals(1, h.network.reached.size)
    }
}
