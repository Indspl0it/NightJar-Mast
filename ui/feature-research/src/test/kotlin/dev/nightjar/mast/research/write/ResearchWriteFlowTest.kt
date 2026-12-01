package dev.nightjar.mast.research.write

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class ResearchWriteFlowTest {

    private val audit = RecordingAudit()

    private fun flow(
        submitter: ResearchWriteSubmitter?,
        unlocked: Boolean = true,
        audit: ResearchWriteAudit? = this.audit,
    ) = ResearchWriteFlow(gate(unlocked), submitter, audit, wallMs = { 5_000L })

    @Test
    fun theWriteIsSentWithTheResearchTrigger() = runTest {
        val submitter = ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, "01") })

        flow(submitter).submit(nvWrite())

        assertEquals(listOf(nvWrite()), submitter.requests)
        assertEquals("research", submitter.requests.single().trigger)
    }

    @Test
    fun anAppliedWriteShowsTheReadBack() = runTest {
        val result = flow(ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, "01") })).submit(nvWrite())

        assertEquals(ResearchWriteOutcome.Applied(TXN, "01"), result.outcome)
        assertTrue(result.audited)
    }

    @Test
    fun eachBridgeRefusalIsShownWithNothingSentAgain() = runTest {
        for (reason in listOf(RefusalReason.OTHER, RefusalReason.HARD_BAN)) {
            val submitter = ScriptedSubmitter({ ResearchWriteOutcome.Refused(reason, "bridge said no", TXN) })

            val result = flow(submitter).submit(nvWrite())

            assertEquals(ResearchWriteOutcome.Refused(reason, "bridge said no", TXN), result.outcome)
            assertEquals(1, submitter.requests.size, "a refusal is never sent again")
        }
    }

    @Test
    fun theImeiBanIsAuditedAsARefusal() = runTest {
        val submitter = ScriptedSubmitter({ ResearchWriteOutcome.Refused(RefusalReason.HARD_BAN, "imei") })

        val result = flow(submitter).submit(nvWrite())

        assertEquals(RefusalReason.HARD_BAN, (result.outcome as ResearchWriteOutcome.Refused).reason)
        assertEquals("nv_write", audit.rows.last().action)
        assertEquals("refused:hard_ban", audit.rows.last().result)
    }

    @Test
    fun aWriteWhoseOldValueWasNotSavedIsStillApplied() = runTest {
        val submitter = ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, "01", oldValueNotSaved = true) })

        val result = flow(submitter).submit(nvWrite())

        assertEquals(ResearchWriteOutcome.Applied(TXN, "01", oldValueNotSaved = true), result.outcome)
        assertEquals("applied:old_value_not_saved", audit.rows.last().result)
    }

    @Test
    fun aFailedWriteShowsItsError() = runTest {
        val outcome = ResearchWriteOutcome.Failed(TXN, "readback_mismatch")

        val result = flow(ScriptedSubmitter({ outcome })).submit(nvWrite())

        assertEquals(outcome, result.outcome)
        assertEquals("failed", audit.rows.last().result)
    }

    @Test
    fun everyAttemptWritesAnAuditRowBeforeAndALinkedRowAfter() = runTest {
        flow(ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, "01") })).submit(nvWrite())

        assertEquals(2, audit.rows.size)
        val (attempt, result) = audit.rows
        assertEquals("submitted", attempt.result)
        assertNull(attempt.journalTxn)
        assertEquals("applied", result.result)
        assertEquals(TXN.toText(), result.journalTxn)
        audit.rows.forEach {
            assertEquals("research_write", it.tool)
            assertEquals("nv_write", it.action)
            assertEquals("/nv/item_files/modem/lte/test_knob", it.target)
            assertTrue(it.isWrite)
            assertEquals(5_000L, it.tsMs)
        }
    }

    @Test
    fun aRefusedAttemptIsAuditedWithItsTransaction() = runTest {
        flow(ScriptedSubmitter({ ResearchWriteOutcome.Refused(RefusalReason.HARD_BAN, "", TXN) })).submit(nvWrite())

        assertEquals(listOf("submitted", "refused:hard_ban"), audit.rows.map { it.result })
        assertEquals(TXN.toText(), audit.rows.last().journalTxn)
    }

    @Test
    fun aClosedGateRefusesAndSendsNothing() = runTest {
        val submitter = ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, "01") })

        val result = flow(submitter, unlocked = false).submit(nvWrite())

        assertEquals(RefusalReason.LOCKED, (result.outcome as ResearchWriteOutcome.Refused).reason)
        assertTrue(submitter.requests.isEmpty())
        assertEquals(listOf("submitted", "refused:locked"), audit.rows.map { it.result })
    }

    @Test
    fun withoutAWritePathTheAttemptIsAuditedAndNotAvailable() = runTest {
        val result = flow(submitter = null).submit(nvWrite())

        assertEquals(ResearchWriteOutcome.NotAvailable, result.outcome)
        assertEquals(listOf("submitted", "not_available"), audit.rows.map { it.result })
    }

    @Test
    fun aFailedAuditDoesNotStopTheWriteAndIsReported() = runTest {
        val submitter = ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, "01") })

        val result = flow(submitter, audit = RecordingAudit(fail = true)).submit(nvWrite())

        assertEquals(1, submitter.requests.size)
        assertFalse(result.audited)
        val noTable = flow(submitter, audit = null).submit(nvWrite())
        assertFalse(noTable.audited)
    }

    @Test
    fun aSubmitterThatThrowsGivesAFailure() = runTest {
        val result = flow(ScriptedSubmitter({ throw IllegalStateException("socket closed") })).submit(nvWrite())

        assertEquals(ResearchWriteOutcome.Failed(null, "IllegalStateException"), result.outcome)
        assertEquals("failed", audit.rows.last().result)
    }

    @Test
    fun bridgeTextIsCleanedAndBounded() = runTest {
        val long = "line\none\u0000" + "x".repeat(500)

        val result = flow(ScriptedSubmitter({ ResearchWriteOutcome.Refused(RefusalReason.OTHER, long) })).submit(nvWrite())

        val detail = (result.outcome as ResearchWriteOutcome.Refused).detail
        assertTrue(detail.length <= ResearchWriteText.MAX_DETAIL)
        assertTrue(detail.none { it.isISOControl() })
    }

    @Test
    fun recentWritesAreBoundedAndAFailingJournalGivesNone() = runTest {
        val records = (1..40).map {
            ResearchWriteRecord(TXN, WriteKind.NV_ITEM, "/nv/item_files/t$it", it.toLong(), ResearchWriteOutcome.Applied(TXN, null))
        }
        assertEquals(ResearchWriteFlow.RECENT_LIMIT, flow(ScriptedSubmitter({ ResearchWriteOutcome.NotAvailable }, records)).recent().size)

        val failing = object : ResearchWriteSubmitter {
            override suspend fun submit(request: ResearchWriteRequest) = ResearchWriteOutcome.NotAvailable
            override suspend fun recent(limit: Int): List<ResearchWriteRecord> = throw IllegalStateException("journal closed")
        }
        assertEquals(emptyList(), flow(failing).recent())
        assertEquals(emptyList(), flow(submitter = null).recent())
    }

    @Test
    fun aRequestNeedsAPrintableBoundedTargetAndValue() {
        assertFailsWith<IllegalArgumentException> { ResearchWriteRequest(WriteKind.NV_ITEM, " ", null, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { ResearchWriteRequest(WriteKind.NV_ITEM, "/nv/a\nb", null, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { ResearchWriteRequest(WriteKind.NV_ITEM, "/" + "a".repeat(600), null, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> {
            ResearchWriteRequest(WriteKind.NV_ITEM, "/nv/a", null, ByteArray(ResearchWriteRequest.MAX_VALUE_BYTES + 1))
        }
        val bytes = byteArrayOf(1)
        val request = ResearchWriteRequest(WriteKind.NV_ITEM, "/nv/a", null, bytes)
        bytes[0] = 9
        assertEquals(1, request.next().single().toInt(), "the request keeps its own copy")
    }
}
