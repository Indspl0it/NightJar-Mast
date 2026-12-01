package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FindingCodecTest {

    @Test
    fun encodedFindingDecodesToTheSameFields() {
        val finding = finding(sim = SimSlot.DEVICE, evidenceSeqs = listOf(Long.MAX_VALUE, 1L, 1L)).copy(
            formatArgs = listOf(
                FindingFormatArg.Number(-5),
                FindingFormatArg.Decimal(3.0),
                FindingFormatArg.Decimal(2.5),
                FindingFormatArg.Hashed("0123456789abcdef"),
                FindingFormatArg.Token("lte.b3"),
            ),
        )

        val decoded = FindingCodec.decode(FindingCodec.encode(finding))
        val detail = assertNotNull(decoded.detail)

        assertEquals(finding.gatesEvaluated, decoded.gates)
        assertEquals(SimSlot.DEVICE, detail.sim)
        assertEquals(finding.incidentType, detail.incidentType)
        assertEquals(finding.phenomenon, detail.phenomenon)
        assertEquals(finding.tags, detail.tags)
        assertEquals(finding.clusterKey, detail.clusterKey)
        assertEquals(finding.rateBased, detail.rateBased)
        assertEquals(finding.confidence, detail.confidence)
        assertEquals(finding.evidenceSeqs, detail.evidenceSeqs)
        assertEquals(finding.formatArgs, detail.formatArgs)
    }

    @Test
    fun theSourceEventIsKeptAndAFindingWithoutOneWritesNoKey() {
        for (seq in listOf(0L, 42L, Long.MAX_VALUE)) {
            val decoded = FindingCodec.decode(FindingCodec.encode(finding().copy(sourceEventSeq = seq)))
            assertEquals(seq, assertNotNull(decoded.detail).sourceEventSeq)
        }

        val without = FindingCodec.encode(finding())
        assertTrue("source_seq" !in without)
        assertNull(assertNotNull(FindingCodec.decode(without).detail).sourceEventSeq)
    }

    @Test
    fun theSourceAndBackendOfTheSourceEventAreKeptAndAnOldDetailReadsThemAsNull() {
        val full = finding().copy(sourceEventSeq = 7L, sourceEventSource = 3, sourceEventBackend = "qualcomm")
        val detail = assertNotNull(FindingCodec.decode(FindingCodec.encode(full)).detail)
        assertEquals(7L, detail.sourceEventSeq)
        assertEquals(3, detail.sourceEventSource)
        assertEquals("qualcomm", detail.sourceEventBackend)

        val old = FindingCodec.encode(finding().copy(sourceEventSeq = 7L))
        assertTrue("source_src" !in old && "source_backend" !in old)
        val oldDetail = assertNotNull(FindingCodec.decode(old).detail)
        assertNull(oldDetail.sourceEventSource)
        assertNull(oldDetail.sourceEventBackend)
    }

    @Test
    fun aSourceEventThatIsNotAWholeNumberReadsAsUnknownAndTheDetailStillLoads() {
        val good = FindingCodec.encode(finding().copy(sourceEventSeq = 42L))
        for (bad in listOf("\"42\"", "4.5", "null", "true")) {
            val text = good.replace("\"source_seq\":42", "\"source_seq\":$bad")
            assertTrue(text != good, "the test edit did not apply")
            val detail = assertNotNull(FindingCodec.decode(text).detail, bad)
            assertNull(detail.sourceEventSeq, bad)
            assertEquals(finding().evidenceSeqs, detail.evidenceSeqs)
        }
    }

    @Test
    fun theOriginalListFormatGivesGatesWithoutDetail() {
        val decoded = FindingCodec.decode(
            """[{"gate":"arrival","fired":true,"explanation":"gate_arrival"},{"gate":"unknown","fired":true}]""",
        )

        assertEquals(listOf(GateResult(GateId.ARRIVAL, true, "gate_arrival", emptyMap())), decoded.gates)
        assertNull(decoded.detail)
    }

    @Test
    fun malformedTextGivesNothingAndNeverThrows() {
        for (text in listOf("", "not json", "{", "[1,2", """{"gates":5}""", "null")) {
            val decoded = FindingCodec.decode(text)
            assertTrue(decoded.gates.isEmpty(), text)
            assertNull(decoded.detail, text)
        }
    }

    @Test
    fun aGateWithoutExplanationOrFiredFlagIsSkipped() {
        val decoded = FindingCodec.decode(
            """[{"gate":"arrival","fired":true},{"gate":"coverage_hole","explanation":"x"},""" +
                """{"gate":"home_network","fired":"yes","explanation":"x"}]""",
        )

        assertTrue(decoded.gates.isEmpty())
    }

    @Test
    fun aDetailWithAnInvalidFieldIsDroppedAsAWhole() {
        val good = FindingCodec.encode(finding())
        val badConfidence = good.replace("\"confidence\":2", "\"confidence\":0")
        val badArg = good.replace("\"***0001\"", "\"plain-text\"")
        val noSeqs = good.replace(Regex("\"evidence_seqs\":\\[[^\\]]*\\]"), "\"evidence_seqs\":[]")

        for (text in listOf(badConfidence, badArg, noSeqs)) {
            assertTrue(text != good, "the test edit did not apply")
            val decoded = FindingCodec.decode(text)
            assertNull(decoded.detail)
            assertEquals(finding().gatesEvaluated, decoded.gates)
        }
    }

    @Test
    fun aDetailWithAnIncidentTypeThatNoLongerExistsIsDroppedAndNeverThrows() {
        val good = FindingCodec.encode(finding())
        val removed = good.replace(Regex("\"type\":\"[a-z_0-9]+\""), "\"type\":\"call_untrusted_tower\"")

        assertTrue(removed != good, "the test edit did not apply")
        val decoded = FindingCodec.decode(removed)
        assertNull(decoded.detail)
        assertEquals(finding().gatesEvaluated, decoded.gates)
    }
}
