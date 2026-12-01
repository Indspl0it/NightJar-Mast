package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.store.export.chain.Jcs
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.MAX_SAFE_INTEGER
import kotlin.test.Test
import kotlin.test.assertEquals

class RecordDataTest {

    @Test
    fun integersOutsideTheExactRangeBecomeText() {
        assertEquals(JsonInt(MAX_SAFE_INTEGER), RecordData.int(MAX_SAFE_INTEGER))
        assertEquals(JsonString("9007199254740992"), RecordData.int(MAX_SAFE_INTEGER + 1))
        assertEquals(JsonString(Long.MIN_VALUE.toString()), RecordData.int(Long.MIN_VALUE))
        assertEquals(JsonNull, RecordData.int(null))
    }

    @Test
    fun loneSurrogateBecomesReplacementCharacter() {
        val high = Char(0xD800)
        val low = Char(0xDC00)
        val replacement = Char(0xFFFD)
        assertEquals(JsonString("a${replacement}b"), RecordData.text("a${high}b"))
        assertEquals(JsonString("a$replacement"), RecordData.text("a$low"))
        assertEquals(JsonString("$replacement$replacement"), RecordData.text("$low$high"))
        // A valid pair is kept as it is.
        assertEquals(JsonString("x$high${low}y"), RecordData.text("x$high${low}y"))
        assertEquals(JsonString("plain"), RecordData.text("plain"))
    }

    @Test
    fun gatesThatAreNotIntegerJsonStayText() {
        val broken = CollectorFixture.finding(1, 1, 0).copy(gatesEvaluated = "[{\"gate\":")
        assertEquals(JsonString("[{\"gate\":"), RecordData.finding(broken, emptyList()).fields["gates_evaluated"])

        val fraction = CollectorFixture.finding(1, 1, 0).copy(gatesEvaluated = "[{\"w\":0.5}]")
        assertEquals(JsonString("[{\"w\":0.5}]"), RecordData.finding(fraction, emptyList()).fields["gates_evaluated"])
    }

    @Test
    fun findingLeavesOutSeverity() {
        val data = RecordData.finding(CollectorFixture.finding(1, 1, 0), listOf(3, 4))
        assertEquals(null, data.fields["severity"])
        assertEquals("[3,4]", Jcs.serialize(data.fields.getValue("evidence_event_ids")))
    }

    @Test
    fun eventElapsedTimeIsAlwaysText() {
        val data = RecordData.event(CollectorFixture.event(1, 1, 0, null, byteArrayOf(0x0a), elapsedNs = 12))
        assertEquals(JsonString("12"), data.fields["ts_elapsed_ns"])
        assertEquals(JsonString("0a"), data.fields["payload_hex"])
        assertEquals(JsonNull, data.fields["raw_refs_hex"])
        assertEquals(JsonNull, data.fields["sim_id"])
    }

    @Test
    fun exportGapWithUnknownCountHasNullCount() {
        val data = RecordData.exportGap(ExportGapCause.EXPORT_LIMIT, ExportGapScope.EVENTS, 5, null, null)
        assertEquals(
            """{"cause":"export_limit","count":null,"end_ms":null,"id":null,"origin":"export","ref_id":null,""" +
                """"scope":"events","sim_id":null,"start_ms":5}""",
            Jcs.serialize(data),
        )
    }
}
