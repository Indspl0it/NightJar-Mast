package dev.nightjar.mast.research.testrule.corpus

import java.io.ByteArrayInputStream
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CorpusImportTest {
    private fun read(bytes: ByteArray, limits: ZipLimits = ZipLimits()) =
        readCorpusZip(ByteArrayInputStream(bytes), limits)

    @Test
    fun aLabelledZipGivesTheCaptureLabelsAndHash() {
        val ok = assertIs<ZipResult.Ok>(read(fixtureZip()))
        assertEquals("capture.qmdl", ok.trace.captureName)
        assertEquals(CaptureFormat.QMDL, ok.trace.format)
        assertEquals(TraceOrigin.SRSRAN, ok.trace.origin)
        assertEquals(4, ok.trace.labels.size)
        assertEquals(3, ok.trace.labels.count { it.attack })
        assertEquals(sha256Hex(FIXTURE_CAPTURE), ok.trace.sha256)
        assertEquals(64, ok.trace.sha256.length)
    }

    @Test
    fun junkEntriesAreSkippedAndAPcapIsAccepted() {
        val zip = zipOf(
            "__MACOSX/._x.pcap" to byteArrayOf(1),
            "x.PCAP" to byteArrayOf(1, 2),
            "labels.json" to FIXTURE_LABELS.toByteArray(),
        )
        assertEquals(CaptureFormat.PCAP, assertIs<ZipResult.Ok>(read(zip)).trace.format)
    }

    @Test
    fun theZipShapeIsChecked() {
        val labels = "labels.json" to FIXTURE_LABELS.toByteArray()
        val qmdl = "a.qmdl" to byteArrayOf(1)
        assertEquals(ZipProblemKind.NO_CAPTURE, refused(zipOf(labels)))
        assertEquals(ZipProblemKind.NO_LABELS, refused(zipOf("a.qmdl" to byteArrayOf(1))))
        assertEquals(
            ZipProblemKind.MORE_THAN_ONE_CAPTURE,
            refused(zipOf("a.qmdl" to byteArrayOf(1), "b.pcap" to byteArrayOf(1), labels)),
        )
        assertEquals(ZipProblemKind.UNEXPECTED_FILE, refused(zipOf(qmdl, "run.sh" to byteArrayOf(1))))
        assertEquals(ZipProblemKind.UNSAFE_NAME, refused(zipOf("../a.qmdl" to byteArrayOf(1), labels)))
        assertEquals(ZipProblemKind.EMPTY_CAPTURE, refused(zipOf("a.qmdl" to ByteArray(0), labels)))
        assertEquals(ZipProblemKind.NOT_A_ZIP, refused("not a zip".toByteArray()))
        assertEquals(ZipProblemKind.LABELS_NOT_TEXT, refused(zipOf(qmdl, "labels.json" to byteArrayOf(-1, -2))))
    }

    @Test
    fun sizeLimitsAreCheckedWhileReading() {
        val zip = zipOf("a.qmdl" to ByteArray(2048), "labels.json" to FIXTURE_LABELS.toByteArray())
        assertEquals(ZipProblemKind.TOO_LARGE, refused(zip, ZipLimits(maxCaptureBytes = 1024)))
        val many = zipOf(*Array(5) { "junk/._$it" to byteArrayOf(1) })
        assertEquals(ZipProblemKind.TOO_MANY_ENTRIES, refused(many, ZipLimits(maxEntries = 4)))
    }

    @Test
    fun badLabelsListEveryProblemWithItsEntry() {
        val text = """[
            {"from_ms": 5, "to_ms": 1, "attack": true, "signal_ids": ["ok_signal"]},
            {"from_ms": -1, "to_ms": 1, "attack": "yes", "signal_ids": ["Bad ID"]},
            {"from_ms": 1, "to_ms": 2, "attack": true, "signal_ids": [], "note": "x"}
        ]"""
        val qmdl = "a.qmdl" to byteArrayOf(1)
        val bad = assertIs<ZipResult.BadLabels>(read(zipOf(qmdl, "labels.json" to text.toByteArray())))
        val kinds = bad.problems.map { it.kind to it.index }
        assertTrue(LabelProblemKind.END_BEFORE_START to 0 in kinds)
        assertTrue(LabelProblemKind.NEGATIVE_TIME to 1 in kinds)
        assertTrue(LabelProblemKind.WRONG_TYPE to 1 in kinds)
        assertTrue(LabelProblemKind.BAD_SIGNAL_ID to 1 in kinds)
        assertTrue(LabelProblemKind.ATTACK_WITHOUT_SIGNAL to 2 in kinds)
        assertTrue(LabelProblemKind.UNKNOWN_FIELD to 2 in kinds)
    }

    @Test
    fun labelFileShapes() {
        assertIs<LabelsResult.Invalid>(parseLabels("[]"))
        assertIs<LabelsResult.Invalid>(parseLabels("{\"origin\": \"mars\", \"labels\": []}"))
        assertIs<LabelsResult.Invalid>(parseLabels("[1, 2"))
        assertIs<LabelsResult.Invalid>(parseLabels("{\"a\": 1, \"a\": 2}"))
        val array = assertIs<LabelsResult.Ok>(
            parseLabels("""[{"from_ms": 0, "to_ms": 1, "attack": false, "signal_ids": [], "origin": "rayhunter"}]"""),
        )
        assertEquals(TraceOrigin.RAYHUNTER, array.origin)
        val plain = """[{"from_ms": 0, "to_ms": 1, "attack": false, "signal_ids": []}]"""
        val other = assertIs<LabelsResult.Ok>(parseLabels(plain))
        assertEquals(TraceOrigin.OTHER, other.origin)
    }

    @Test
    fun deepNestingIsRefusedWithoutACrash() {
        val deep = "[".repeat(10_000) + "]".repeat(10_000)
        assertIs<JsonResult.Invalid>(MiniJson.parse(deep))
    }

    private fun refused(bytes: ByteArray, limits: ZipLimits = ZipLimits()): ZipProblemKind =
        assertIs<ZipResult.Refused>(read(bytes, limits)).kind
}
