package dev.nightjar.mast.store.export.html

import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.RecordType
import dev.nightjar.mast.store.export.redact.RedactionProfile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
class SummaryHtmlTest {

    private lateinit var strings: SummaryStrings
    private lateinit var css: String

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
        sim: Long = 1,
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
            "sim_ids" to JsonArray(listOf(i(sim))),
            "cells" to JsonArray(emptyList()),
            "actions" to JsonArray(actions),
        ),
    )

    private fun finding(
        incidentId: Long,
        strength: String,
        ts: Long,
        cellKey: String?,
        sim: Long = 1,
    ) = CollectedRecord(
        RecordType.FINDING,
        ts,
        JsonObject(
            "id" to i(ts),
            "incident_id" to i(incidentId),
            "strength" to s(strength),
            "cell_key" to (cellKey?.let(::s) ?: JsonNull),
            "ts_ms" to i(ts),
            "sim_id" to i(sim),
        ),
    )

    private fun event(ts: Long, cellKey: String?, type: Long = 11, sim: Long? = 1) = CollectedRecord(
        RecordType.EVENT,
        ts,
        JsonObject(
            "id" to i(ts),
            "ts_ms" to i(ts),
            "type" to i(type),
            "cell_key" to (cellKey?.let(::s) ?: JsonNull),
            "sim_id" to (sim?.let(::i) ?: JsonNull),
        ),
    )

    private fun action(feature: String, outcome: String, ts: Long): JsonValue =
        JsonObject("feature_id" to s(feature), "outcome" to s(outcome), "ts_ms" to i(ts))

    private val t0 = 1_767_225_600_000L
    private val minute = 60_000L

    private fun forced2gRecords(): List<CollectedRecord> = listOf(
        incident(7, "forced_2g", 2, t0, t0 + 5 * minute, t0 + 6 * minute, actions = listOf(action("block_2g", "applied", t0 + 2 * minute))),
        event(t0 - minute, "lte:001-01:1:256"),
        event(t0, "gsm:001-01:2:300"),
        event(t0 + minute, "gsm:001-01:2:300"),
        event(t0 + 4 * minute, "lte:001-01:1:256"),
        event(t0 + 100 * minute, "nr:001-01:1:9"),
        finding(7, "strong", t0, "gsm:001-01:2:300"),
        finding(7, "medium", t0 + minute, null),
        finding(7, "weak", t0 + 2 * minute, null),
    )

    // ---- Model ----------------------------------------------------------------------------------

    @Test
    fun theModelHoldsTheLadderTheEvidenceAndTheActions() {
        val model = SummaryModelBuilder.build(forced2gRecords(), createdMs = t0 + 10 * minute)

        val incident = model.incidents.single()
        assertEquals(SummaryVerdict.LIKELY_ATTACK, incident.verdict)
        assertEquals("forced_2g", incident.kindKey)
        assertEquals(NetworkLabel(NetLevel.LTE, "001-01"), incident.network)
        assertFalse(incident.open)
        val ladder = assertIs<StoryChart.Ladder>(incident.chart)
        assertEquals(listOf(NetLevel.LTE, NetLevel.GSM, NetLevel.LTE), ladder.points.map { it.level })
        assertEquals(EvidenceWeights(strong = 1, medium = 1, weak = 1), incident.evidence)
        assertEquals(listOf(ActionSummary("block_2g", "applied", t0 + 2 * minute)), incident.actions)
        assertEquals(RedactionProfile.DEFAULT, model.redaction)
        assertEquals(9L, model.recordCount)
    }

    @Test
    fun twoSimsOnDifferentNetworksGiveAFlatLadderForEachIncident() {
        val records = mutableListOf(
            incident(1, "forced_2g", 1, t0, t0 + 10 * minute, t0 + 11 * minute, cellKey = "lte:001-01:1:256", sim = 1),
            incident(2, "forced_2g", 1, t0, t0 + 10 * minute, t0 + 11 * minute, cellKey = "nr:001-01:1:9", sim = 2),
        )
        for (m in 0..8) {
            records += event(t0 + m * minute, "lte:001-01:1:256", sim = 1)
            records += event(t0 + m * minute + 1, "nr:001-01:1:9", sim = 2)
        }
        // An event without a SIM belongs to no incident.
        records += event(t0 + 2 * minute + 2, "gsm:001-01:2:300", sim = null)

        val incidents = SummaryModelBuilder.build(records, createdMs = t0).incidents

        assertEquals(
            listOf(NetLevel.LTE),
            assertIs<StoryChart.Ladder>(incidents.single { it.id == 1L }.chart).points.map { it.level },
        )
        assertEquals(
            listOf(NetLevel.NR),
            assertIs<StoryChart.Ladder>(incidents.single { it.id == 2L }.chart).points.map { it.level },
        )
    }

    @Test
    fun theRecordCountIsTheCountOfTheBundleWhenTheWriterGivesOne() {
        val records = listOf(incident(1, "forced_2g", 1, t0, t0, t0 + minute))

        assertEquals(1L, SummaryModelBuilder.build(records, createdMs = t0).recordCount)
        assertEquals(698L, SummaryModelBuilder.build(records, createdMs = t0, recordCount = 698L).recordCount)
    }

    @Test
    fun anIncidentWithoutNetworkDataHasNoChart() {
        val records = listOf(incident(4, "sim_command", 0, t0, t0, t0, cellKey = null))

        val incident = SummaryModelBuilder.build(records, createdMs = t0).incidents.single()

        assertEquals(StoryChart.None, incident.chart)
        assertEquals(NetworkLabel(null, null), incident.network)
        assertEquals(SummaryVerdict.INFO, incident.verdict)
    }

    @Test
    fun unsafeOrUnknownCodesBecomeOther() {
        assertEquals("other", SummaryModelBuilder.code("forced_2g_001010000000001"))
        assertEquals("other", SummaryModelBuilder.code("Block 2G"))
        assertEquals("other", SummaryModelBuilder.code(null))
        assertEquals("block_2g", SummaryModelBuilder.code("block_2g"))
        assertEquals(SummaryVerdict.UNKNOWN, SummaryVerdict.of(9))
        assertEquals(NetworkLabel(null, null), SummaryModelBuilder.network("not a cell key"))
    }

    @Test
    fun badIncidentRecordsAreLeftOutWithoutAThrow() {
        val broken = CollectedRecord(RecordType.INCIDENT, 0, JsonObject("id" to s("seven")))
        val noOpenTime = CollectedRecord(RecordType.INCIDENT, 0, JsonObject("id" to i(8)))

        val model = SummaryModelBuilder.build(listOf(broken, noOpenTime), createdMs = t0, chainHead = "<script>")

        assertTrue(model.incidents.isEmpty())
        assertEquals(null, model.chainHead)
    }

    // ---- HTML -----------------------------------------------------------------------------------

    private fun render(records: List<CollectedRecord>, redaction: RedactionProfile = RedactionProfile.DEFAULT): String {
        val model = SummaryModelBuilder.build(
            records,
            redaction = redaction,
            createdMs = t0 + 10 * minute,
            fromMs = t0 - 60 * minute,
            toMs = t0 + 60 * minute,
            chainHead = "ab".repeat(32),
        )
        return SummaryHtmlRenderer(css, strings).render(model)
    }

    @Test
    fun theHtmlIsSelfContained() {
        val html = render(forced2gRecords())

        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("Content-Security-Policy"))
        assertTrue(html.contains(SummaryHtmlRenderer.CSP))
        assertTrue(html.contains("<style>"))
        for (forbidden in listOf("http://", "https://", "<script", "<link", "<img", "<iframe", "src=", "href=", "url(", "@import")) {
            assertFalse(html.contains(forbidden, ignoreCase = true), "The summary must not hold $forbidden")
        }
    }

    @Test
    fun eachIncidentShowsEveryPart() {
        val html = render(forced2gRecords())

        assertTrue(html.contains(strings.get(SummaryText.VERDICT_LIKELY_ATTACK)))
        assertTrue(html.contains(strings.get(SummaryText.KIND_FORCED_2G)))
        assertTrue(html.contains("role=\"img\""))
        assertTrue(html.contains("class=\"net-2g\""))
        assertTrue(html.contains("<th scope=\"row\">Findings</th><td>Strong: 1, Medium: 1, Weak: 1</td>"))
        assertTrue(html.contains("<th scope=\"row\">Time (UTC)</th><td>2026-01-01 00:00 to 2026-01-01 00:06</td>"))
        assertTrue(html.contains("block_2g"))
        for (gone in listOf(SummaryText.CHART_HEADING, SummaryText.HARMLESS_HEADING, SummaryText.ACTIONS_HEADING, SummaryText.LIMITS_HEADING)) {
            assertFalse(html.contains(Html.escape(strings.get(gone))), "The page still shows $gone")
        }
        assertTrue(html.contains("NightJar evidence report"))
        assertTrue(html.contains(strings.get(SummaryText.VERIFY_HEADING)))
        assertTrue(html.contains("ab".repeat(32)))
    }

    @Test
    fun theDefaultSummaryStatesThatIdentifiersAreHiddenAndShowsNoCellNumber() {
        val records = forced2gRecords() + incident(
            9,
            "forced_2g_001010000000001",
            1,
            t0 + minute,
            t0 + 2 * minute,
            t0 + 2 * minute,
            actions = listOf(action("feature_001010000000001", "applied", t0)),
        )
        val html = render(records)

        assertTrue(html.contains(Html.escape(strings.get(SummaryText.PDF_MASKING_ON))))
        assertFalse(html.contains("001010000000001"))
        // The summary names the network, not the cell.
        assertFalse(html.contains("lte:001-01:1:256"))
        assertFalse(html.contains("gsm:001-01:2:300"))
        assertTrue(html.contains("001-01"))
        assertTrue(html.contains(strings.get(SummaryText.KIND_OTHER)))
    }

    @Test
    fun anUnredactedBundleSaysSo() {
        val html = render(forced2gRecords(), RedactionProfile.UNREDACTED)

        assertTrue(html.contains(Html.escape(strings.get(SummaryText.PDF_MASKING_OFF))))
        assertFalse(html.contains(Html.escape(strings.get(SummaryText.PDF_MASKING_ON))))
    }

    @Test
    fun anEmptyBundleSaysThatItHasNoIncidents() {
        val html = render(emptyList())

        assertTrue(html.contains(strings.get(SummaryText.NO_INCIDENTS)))
        assertTrue(html.contains(strings.get(SummaryText.VERIFY_HEADING)))
    }

    @Test
    fun theRendererRefusesAStyleSheetThatCouldFetchOrBreakOut() {
        assertFailsWith<IllegalArgumentException> { SummaryHtmlRenderer("body{background:url(x)}", strings) }
        assertFailsWith<IllegalArgumentException> { SummaryHtmlRenderer("@import 'x';", strings) }
        assertFailsWith<IllegalArgumentException> { SummaryHtmlRenderer("</style><script>", strings) }
        assertFailsWith<IllegalArgumentException> { SummaryHtmlRenderer(css, strings, languageTag = "en\"><x") }
    }

    @Test
    fun escapingAndTimesAreSafe() {
        assertEquals("&lt;a href=&quot;x&quot;&gt;&amp;&#39;", Html.escape("<a href=\"x\">&'"))
        val renderer = SummaryHtmlRenderer(css, strings)
        assertEquals("1970-01-01 00:00 UTC", renderer.time(0))
        assertTrue(renderer.time(Long.MAX_VALUE).isNotEmpty())
    }

    @Test
    fun everySummaryTextHasAResource() {
        val app = RuntimeEnvironment.getApplication()
        for (text in SummaryText.entries) {
            assertTrue(app.getString(text.resId).isNotBlank(), "No text for $text")
        }
        for (kind in listOf("forced_2g", "encryption_off", "info", "unknown_kind")) {
            assertTrue(SummaryText.harmless(kind).isNotEmpty())
        }
        assertEquals(SummaryText.KIND_OTHER, SummaryText.kind("unknown_kind"))
    }
}
