package dev.nightjar.mast.research.celllock

import dev.nightjar.mast.research.write.RecordingAudit
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.gate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CellLockFlowTest {
    private val audit = RecordingAudit()

    private fun flow(port: CellBandLockPort?, open: Boolean = true, sink: RecordingAudit? = audit) =
        CellLockFlow(gate(open), port, sink, wallMs = { 5L })

    @Test
    fun aLockGoesToThePortAndEveryAttemptIsAudited() = runTest {
        val port = ScriptedLockPort()

        val result = flow(port).lock(lockRequest())

        assertEquals(ResearchWriteOutcome.Applied(LOCK_TXN, readBack = null), result.outcome)
        assertTrue(result.audited)
        assertEquals(listOf<PortCall>(PortCall.Lock(lockRequest())), port.calls)
        assertEquals(listOf("submitted", "applied"), audit.rows.map { it.result })
        assertEquals(listOf("lock_cell", "lock_cell"), audit.rows.map { it.action })
        assertEquals(listOf(CellLockFlow.AUDIT_TOOL, CellLockFlow.AUDIT_TOOL), audit.rows.map { it.tool })
        assertEquals(listOf("sim1/lte/arfcn1300/pci123", "sim1/lte/arfcn1300/pci123"), audit.rows.map { it.target })
        assertNull(audit.rows[0].journalTxn)
        assertEquals("77", audit.rows[1].journalTxn)
    }

    @Test
    fun aRemovalGoesToThePortWithItsOwnAuditAction() = runTest {
        val port = ScriptedLockPort()

        val result = flow(port).unlock(1, LockNetType.NR)

        assertIs<ResearchWriteOutcome.Applied>(result.outcome)
        assertEquals(listOf<PortCall>(PortCall.Unlock(1, LockNetType.NR)), port.calls)
        assertEquals(listOf("unlock_cell", "unlock_cell"), audit.rows.map { it.action })
        assertEquals("sim2/nr", audit.rows.last().target)
    }

    @Test
    fun researchModeOffSendsNothing() = runTest {
        val port = ScriptedLockPort()

        val lock = flow(port, open = false).lock(lockRequest())
        val unlock = flow(port, open = false).unlock(0, LockNetType.LTE)

        assertEquals(ResearchWriteOutcome.Refused(RefusalReason.LOCKED, ""), lock.outcome)
        assertEquals(ResearchWriteOutcome.Refused(RefusalReason.LOCKED, ""), unlock.outcome)
        assertTrue(port.calls.isEmpty())
        assertEquals(listOf("submitted", "refused:locked", "submitted", "refused:locked"), audit.rows.map { it.result })
    }

    @Test
    fun aBuildWithoutAPortSaysNotAvailable() = runTest {
        val result = flow(port = null).lock(lockRequest())

        assertEquals(ResearchWriteOutcome.NotAvailable, result.outcome)
        assertEquals(listOf("submitted", "not_available"), audit.rows.map { it.result })
    }

    @Test
    fun aPortThatThrowsGivesAFailedResultWithNoTransaction() = runTest {
        val port = ScriptedLockPort(answer = { throw IllegalStateException("journal closed") })

        val result = flow(port).lock(lockRequest())

        assertEquals(ResearchWriteOutcome.Failed(txn = null, error = "IllegalStateException"), result.outcome)
        assertEquals(listOf("submitted", "failed"), audit.rows.map { it.result })
    }

    @Test
    fun aRefusalDetailIsCleanedAndCut() = runTest {
        val long = "x".repeat(500) + "\n" + "y"
        val port = ScriptedLockPort(answer = { ResearchWriteOutcome.Refused(RefusalReason.OTHER, long, LOCK_TXN) })

        val outcome = assertIs<ResearchWriteOutcome.Refused>(flow(port).lock(lockRequest()).outcome)

        assertTrue(outcome.detail.length <= 200)
        assertFalse(outcome.detail.contains('\n'))
    }

    @Test
    fun anAuditTableThatFailsDoesNotStopTheLock() = runTest {
        val failing = RecordingAudit(fail = true)
        val port = ScriptedLockPort()

        val result = flow(port, sink = failing).lock(lockRequest())

        assertIs<ResearchWriteOutcome.Applied>(result.outcome)
        assertFalse(result.audited)
        assertEquals(1, port.calls.size)
    }

    @Test
    fun aMissingAuditTableIsReportedAsNotAudited() = runTest {
        val result = flow(ScriptedLockPort(), sink = null).lock(lockRequest())

        assertIs<ResearchWriteOutcome.Applied>(result.outcome)
        assertFalse(result.audited)
    }

    @Test
    fun theResultRowIsWrittenEvenWhenTheCallerIsCancelledDuringTheSend() = runTest(UnconfinedTestDispatcher()) {
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val port = ScriptedLockPort(answer = {
            started.complete(Unit)
            release.await()
            ResearchWriteOutcome.Applied(LOCK_TXN, readBack = null)
        })
        val job = launch { flow(port).lock(lockRequest()) }
        started.await()

        job.cancel()
        release.complete(Unit)
        job.join()

        assertEquals(listOf("submitted", "applied"), audit.rows.map { it.result })
    }
}
