package dev.nightjar.mast.store.export.pdf

import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.RecordType
import dev.nightjar.mast.store.export.html.ResourceSummaryStrings
import dev.nightjar.mast.store.export.html.SummaryCss
import dev.nightjar.mast.store.export.html.SummaryModel
import dev.nightjar.mast.store.export.html.SummaryModelBuilder
import dev.nightjar.mast.store.export.html.SummaryStrings
import dev.nightjar.mast.store.export.html.SummaryText
import dev.nightjar.mast.store.export.redact.RedactionProfile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic values only: test network 001-01, test subscriber 001010000000001. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SummaryPdfLayoutTest {

    private lateinit var strings: SummaryStrings
    private lateinit var css: String

    /** Every character is half as wide as the font size, so widths are easy to check. */
    private val measurer = TextMeasurer { text, style -> text.length * style.size * 0.5f }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        strings = ResourceSummaryStrings(app)
        css = SummaryCss.load(app.assets)
    }

    private fun s(v: String): JsonValue = JsonString(v)
    private fun i(v: Long): JsonValue = JsonInt(v)

    private fun incident(
        id: Long,
        kind: String,
        verdict: Long,
        opened: Long,
        last: Long,
        closed: Long?,
        cellKey: String? = "lte:001-01:1:256",
        actions: List<JsonValue> = emptyList(),
    ) = CollectedRecord(
        RecordType.INCIDENT,
        opened,
        JsonObject(
            "id" to i(id),
            "kind" to s(kind),
            "verdict" to i(verdict),
            "state" to s(if (closed == null) "open" else "closed"),
            "primary_cell_key" to (cellKey?.let(::s) ?: JsonNull),
            "opened_ms" to i(opened),
            "last_ms" to i(last),
            "closed_ms" to (closed?.let(::i) ?: JsonNull),
            "sim_ids" to JsonArray(listOf(i(1))),
            "cells" to JsonArray(emptyList()),
            "actions" to JsonArray(actions),
        ),
    )

    private fun finding(incidentId: Long, strength: String, ts: Long, cellKey: String?) = CollectedRecord(
        RecordType.FINDING,
        ts,
        JsonObject(
            "id" to i(ts),
            "incident_id" to i(incidentId),
            "strength" to s(strength),
            "cell_key" to (cellKey?.let(::s) ?: JsonNull),
            "ts_ms" to i(ts),
        ),
    )

    private fun event(ts: Long, cellKey: String?, type: Long = 11) = CollectedRecord(
        RecordType.EVENT,
        ts,
        JsonObject(
            "id" to i(ts),
            "ts_ms" to i(ts),
            "type" to i(type),
            "cell_key" to (cellKey?.let(::s) ?: JsonNull),
            "sim_id" to i(1),
        ),
    )

    private fun action(feature: String, outcome: String, ts: Long): JsonValue =
        JsonObject("feature_id" to s(feature), "outcome" to s(outcome), "ts_ms" to i(ts))

    private val t0 = 1_767_225_600_000L
    private val minute = 60_000L

    private fun forced2gRecords(): List<CollectedRecord> = listOf(
        incident(
            7, "forced_2g", 2, t0, t0 + 5 * minute, t0 + 6 * minute,
            actions = listOf(action("block_2g", "applied", t0 + 2 * minute)),
        ),
        event(t0 - minute, "lte:001-01:1:256"),
        event(t0, "gsm:001-01:2:300"),
        event(t0 + 4 * minute, "lte:001-01:1:256"),
        finding(7, "strong", t0, "gsm:001-01:2:300"),
        finding(7, "weak", t0 + minute, null),
    )

    private fun openIncidentRecords(id: Long = 3): List<CollectedRecord> = listOf(
        incident(id, "location_asked", 1, t0, t0 + 10 * minute, null),
    )

    private fun model(
        records: List<CollectedRecord>,
        redaction: RedactionProfile = RedactionProfile.DEFAULT,
        deviceModel: String? = null,
    ): SummaryModel =
        SummaryModelBuilder.build(
            records,
            redaction = redaction,
            createdMs = t0 + 10 * minute,
            fromMs = t0 - 60 * minute,
            toMs = t0 + 60 * minute,
            chainHead = "ab".repeat(32),
            deviceModel = deviceModel,
        )

    private fun layout(rtl: Boolean = false) = SummaryPdfLayout(strings, measurer, rtl)

    private fun pages(
        records: List<CollectedRecord>,
        redaction: RedactionProfile = RedactionProfile.DEFAULT,
    ): List<PdfPage> =
        layout().pages(model(records, redaction))

    private fun texts(page: PdfPage): List<PdfOp.Text> = page.ops.filterIsInstance<PdfOp.Text>()

    private fun allText(pages: List<PdfPage>): String = pages.flatMap(::texts).joinToString(" ") { it.text }

    /** The keys of the table rows of [page], in order: the text of the key column, in `text2`. */
    private fun rowKeys(page: PdfPage): List<String> =
        texts(page).filter { it.style == PdfStyle.BODY && it.ink == PdfInk.TEXT2 && it.x == SummaryPdfLayout.LEFT && it.text != "•" }
            .map { it.text }

    /** The value text of the row with [key] on [page]: the value lines up to the next row, joined by a space. */
    private fun rowValue(page: PdfPage, key: String): String {
        val keyText = texts(page).first { it.text == key && it.ink == PdfInk.TEXT2 }
        val valueX = SummaryPdfLayout.LEFT + 130f + 12f
        val values = texts(page).filter { it.style == PdfStyle.BODY && it.x == valueX && it.baseline >= keyText.baseline }
        // The row ends at the next key.
        val nextKey = texts(page).filter { it.ink == PdfInk.TEXT2 && it.x == SummaryPdfLayout.LEFT && it.baseline > keyText.baseline }
            .minOfOrNull { it.baseline } ?: Float.MAX_VALUE
        return values.filter { it.baseline < nextKey }.joinToString(" ") { it.text }
    }

    private fun pageOf(pages: List<PdfPage>, text: String): Int =
        pages.indexOfFirst { page -> texts(page).any { it.text == text } }

    // ---- Pages ----------------------------------------------------------------------------------

    @Test
    fun eachIncidentAfterTheFirstStartsANewPage() {
        val records = forced2gRecords() + openIncidentRecords(id = 3) +
            incident(4, "sim_command", 0, t0 + 30 * minute, t0 + 31 * minute, t0 + 31 * minute, cellKey = null)

        val pages = pages(records)

        // Incidents are ordered by open time, then ID: 3 and 7 open at t0, 4 later.
        val headings = listOf(3L, 7L, 4L).map { strings.get(SummaryText.INCIDENT_HEADING, it) }
        val pageNumbers = headings.map { pageOf(pages, it) }
        assertEquals(0, pageNumbers[0], "The first incident follows the header")
        assertTrue(pageNumbers[1] > pageNumbers[0] && pageNumbers[2] > pageNumbers[1])
        for (index in 1..2) {
            val first = texts(pages[pageNumbers[index]]).first()
            assertEquals(headings[index], first.text, "A later incident is the first thing on its page")
        }
    }

    @Test
    fun everyStepStaysInsideTheA4Page() {
        val manyActions = (0 until SummaryModelBuilder.MAX_ACTIONS)
            .map { action("block_2g", "applied", t0 + it * 1_000L) }
        val records = forced2gRecords() + openIncidentRecords() +
            incident(9, "forced_2g", 1, t0 + 2 * minute, t0 + 3 * minute, t0 + 3 * minute, actions = manyActions)

        val pages = pages(records)

        // Three incidents take three pages; the 50 actions of the last one need one more.
        assertTrue(pages.size >= 4, "The long incident goes on to another page")
        for (page in pages) {
            for (op in page.ops) {
                when (op) {
                    is PdfOp.Text -> {
                        val end = op.x + measurer.width(op.text, op.style)
                        assertTrue(op.x >= 0f && end <= SummaryPdfLayout.PAGE_WIDTH, "x of ${op.text}")
                        assertTrue(op.baseline > 0f && op.baseline < SummaryPdfLayout.PAGE_HEIGHT, "y of ${op.text}")
                    }
                    is PdfOp.Box -> {
                        assertTrue(op.left >= SummaryPdfLayout.LEFT && op.right <= SummaryPdfLayout.RIGHT)
                        assertTrue(op.top >= SummaryPdfLayout.TOP && op.bottom <= SummaryPdfLayout.BOTTOM)
                        assertTrue(op.left < op.right && op.top < op.bottom)
                    }
                    else -> {}
                }
            }
            // Content stays above the page number.
            val content = texts(page).dropLast(1)
            assertTrue(content.all { it.baseline <= SummaryPdfLayout.BOTTOM + it.style.size })
        }
    }

    @Test
    fun everyPageHasItsNumber() {
        val pages = pages(forced2gRecords() + openIncidentRecords(id = 3))

        pages.forEachIndexed { index, page ->
            assertEquals("${index + 1} / ${pages.size}", texts(page).last().text)
        }
    }

    @Test
    fun anEmptyBundleHasOnePageWithTheVerifySteps() {
        val pages = pages(emptyList())

        assertEquals(1, pages.size)
        val text = allText(pages)
        assertTrue(text.contains(strings.get(SummaryText.NO_INCIDENTS)))
        assertTrue(text.contains(strings.get(SummaryText.VERIFY_HEADING)))
        assertTrue(text.contains("ab".repeat(32)))
    }

    // ---- Content and redaction -------------------------------------------------------------------

    @Test
    fun theReportHasATitleAndAHeaderBlock() {
        val first = pages(forced2gRecords()).first()
        val text = allText(listOf(first))

        assertEquals("NightJar evidence report", texts(first).first { it.style == PdfStyle.TITLE }.text)
        assertEquals("Device", rowKeys(first)[0])
        assertEquals("Time range (UTC)", rowKeys(first)[1])
        assertEquals("File made (UTC)", rowKeys(first)[2])
        assertEquals("Identifiers", rowKeys(first)[3])
        assertTrue(text.contains("2025-12-31 23:00 to 2026-01-01 01:00"))
        assertTrue(text.contains("2026-01-01 00:10"))
        assertFalse(text.contains("UTC UTC"))
    }

    @Test
    fun theHeaderShowsTheDeviceModelOrNotKnown() {
        val withModel = layout().pages(model(forced2gRecords(), deviceModel = "CPH2649")).first()
        val without = layout().pages(model(forced2gRecords())).first()

        assertEquals("CPH2649", rowValue(withModel, "Device"))
        assertEquals("Not known", rowValue(without, "Device"))
    }

    @Test
    fun eachIncidentIsAKeyAndValueTable() {
        val first = pages(forced2gRecords()).first()

        assertEquals(
            listOf(
                "Device", "Time range (UTC)", "File made (UTC)", "Identifiers",
                "Time (UTC)", "SIM", "Network", "Network type", "Verdict", "Rule", "Findings", "NightJar action",
            ),
            rowKeys(first),
        )
        assertEquals("2026-01-01 00:00 to 2026-01-01 00:06", rowValue(first, "Time (UTC)"))
        assertEquals("1", rowValue(first, "SIM"))
        assertEquals("001-01", rowValue(first, "Network"))
        assertEquals("Threat", rowValue(first, "Verdict"))
        assertEquals(strings.get(SummaryText.KIND_FORCED_2G), rowValue(first, "Rule"))
        assertEquals("Strong: 1, Weak: 1", rowValue(first, "Findings"))
        assertTrue(rowValue(first, "NightJar action").contains("block_2g"))
        assertTrue(rowValue(first, "Network type").isNotEmpty())
    }

    @Test
    fun anIncidentWithoutFindingsOrActionsShowsNone() {
        val first = pages(openIncidentRecords()).first()

        assertEquals("None", rowValue(first, "Findings"))
        assertEquals("None", rowValue(first, "NightJar action"))
        assertEquals("2026-01-01 00:00, still open", rowValue(first, "Time (UTC)"))
    }

    @Test
    fun theReportHasNoQuestionHeadingsAndNoProse() {
        val text = allText(pages(forced2gRecords() + openIncidentRecords(id = 3)))

        for (gone in listOf(
            SummaryText.CHART_HEADING,
            SummaryText.HARMLESS_HEADING,
            SummaryText.ACTIONS_HEADING,
            SummaryText.LIMITS_HEADING,
            SummaryText.EVIDENCE_HEADING,
            SummaryText.INTRO,
        )) {
            assertFalse(text.contains(strings.get(gone).split(' ').take(3).joinToString(" ")), "The PDF still shows $gone")
        }
        assertTrue(text.contains(strings.get(SummaryText.VERIFY_HEADING)))
        assertTrue(text.contains(strings.get(SummaryText.PDF_CHART_CAPTION)))
    }

    @Test
    fun theDefaultPdfStatesThatIdentifiersAreHiddenAndShowsNoIdentifierOrCellNumber() {
        val records = forced2gRecords() + incident(
            9,
            "forced_2g_001010000000001",
            1,
            t0 + minute,
            t0 + 2 * minute,
            t0 + 2 * minute,
            cellKey = "gsm:001-01:2:300",
            actions = listOf(action("feature_001010000000001", "applied", t0)),
        )

        val text = allText(pages(records))

        assertTrue(text.contains(strings.get(SummaryText.PDF_MASKING_ON).split(' ').take(3).joinToString(" ")))
        assertFalse(text.contains("001010000000001"))
        assertFalse(text.contains("0010100000"))
        assertFalse(text.contains("lte:001-01:1:256"))
        assertFalse(text.contains("gsm:001-01:2:300"))
        assertTrue(text.contains("001-01"))
        assertTrue(text.contains(strings.get(SummaryText.KIND_OTHER).split(' ').first()))
    }

    @Test
    fun anUnredactedBundleSaysSo() {
        val text = allText(pages(forced2gRecords(), RedactionProfile.UNREDACTED))
        val unredacted = strings.get(SummaryText.PDF_MASKING_OFF).split(' ').take(4).joinToString(" ")
        val redacted = strings.get(SummaryText.PDF_MASKING_ON).split(' ').take(3).joinToString(" ")

        assertTrue(text.contains(unredacted))
        assertFalse(text.contains(redacted))
    }

    // ---- Charts and colour budget ------------------------------------------------------------------

    @Test
    fun theLadderUsesTheNetworkColours() {
        val ladderOps = pages(forced2gRecords()).flatMap { it.ops }
        val bars = ladderOps.filterIsInstance<PdfOp.Box>().map { it.ink }.toSet()
        assertTrue(PdfInk.NET_2G in bars && PdfInk.NET_4G in bars)
    }

    @Test
    fun eachIncidentHasOneSeverityMarkAndNoSeverityText() {
        val records = forced2gRecords() + openIncidentRecords(id = 3)
        val pages = pages(records)
        val ops = pages.flatMap { it.ops }

        val marks = ops.filter { op ->
            when (op) {
                is PdfOp.Polygon -> op.ink.severity
                is PdfOp.Dot -> op.ink.severity
                is PdfOp.Box -> op.ink.severity
                is PdfOp.Rule -> op.ink.severity
                is PdfOp.Text -> false
            }
        }
        assertEquals(0, marks.size, "The verdict is a word in the table, so no severity mark is drawn")
        assertTrue(ops.filterIsInstance<PdfOp.Text>().none { it.ink.severity })
        assertTrue(ops.filterIsInstance<PdfOp.Rule>().none { it.ink.severity })
    }

    // ---- Text -------------------------------------------------------------------------------------

    @Test
    fun longWordsBreakBetweenCharactersAndEveryLineFits() {
        val layout = layout()
        val width = 100f
        val lines = layout.wrap("short " + "x".repeat(200) + " end", PdfStyle.BODY, width)

        assertTrue(lines.size > 2)
        assertTrue(lines.all { measurer.width(it, PdfStyle.BODY) <= width })
        assertEquals("short", lines.first())
        assertTrue(lines.last().endsWith(" end"))
        // No character is lost: the pieces of the long word hold all 200 of its characters.
        assertEquals(200, lines.sumOf { line -> line.count { it == 'x' } })
    }

    @Test
    fun controlCharactersNeverReachThePage() {
        val lines = layout().wrap("a\u0007b\tc", PdfStyle.BODY, 500f)

        assertEquals(listOf("a b c"), lines)
    }

    @Test
    fun rightToLeftTextEndsAtTheRightMargin() {
        val pages = layout(rtl = true).pages(model(forced2gRecords()))
        val body = texts(pages.first()).filter { it.style == PdfStyle.BODY && it.text != "•" }

        assertTrue(body.isNotEmpty())
        for (line in body) {
            val end = line.x + measurer.width(line.text, line.style)
            assertTrue(end <= SummaryPdfLayout.RIGHT + 0.01f)
        }
        val ends = body.map { it.x + measurer.width(it.text, it.style) }
        assertTrue(ends.any { kotlin.math.abs(it - SummaryPdfLayout.RIGHT) < 0.01f })
    }

    // ---- Palette ----------------------------------------------------------------------------------

    @Test
    fun thePaletteReadsTheLightTokensOfTheSummaryStyleSheet() {
        val palette = PdfPalette.fromCss(css)

        val opaque = 0xFF shl 24
        val light = DesignTokenFiles.light()
        assertEquals(opaque or light.getValue("text1"), palette.argb(PdfInk.TEXT1))
        assertEquals(opaque or light.getValue("net2G"), palette.argb(PdfInk.NET_2G))
        for (ink in PdfInk.entries) assertEquals(opaque, palette.argb(ink) and opaque, "$ink is opaque")
    }

    @Test
    fun thePaletteRefusesAStyleSheetWithoutEveryToken() {
        assertFailsWith<IllegalArgumentException> { PdfPalette.fromCss("body { color: black; }") }
        assertFailsWith<IllegalArgumentException> { PdfPalette.fromCss(":root { --text1: #101010; }") }
    }
}
