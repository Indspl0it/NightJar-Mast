package dev.nightjar.mast.research.write

import dev.nightjar.mast.dal.api.plugin.TxnId
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Fault test: the app stops between the journal records "begun" and "committed". The journal and
 * the modem value outlive the process. At the next start the journal resolution settles the open
 * transaction by the value on the modem: the new value commits, the previous value aborts, any
 * other value fails the transaction and nothing is written back. The write step then shows the
 * settled result, and the attempt is on record in the audit table.
 */
class ResearchWriteFaultTest {

    /** Stands for the end of the process: nothing after it runs. */
    private class ProcessStopped : Error("process stopped")

    private enum class State { BEGUN, COMMITTED, ABORTED, FAILED }

    private class Txn(val id: TxnId, val request: ResearchWriteRequest, var state: State)

    /** The journal file and the modem value. Both outlive the process. */
    private class Device(var value: ByteArray) {
        val journal = mutableListOf<Txn>()
    }

    /**
     * A journalled write path that stops the process after [stopAfter]: "begun" (before the write
     * reaches the modem) or "written" (after the write, before "committed").
     */
    private class StoppingSubmitter(private val device: Device, private val stopAfter: String) : ResearchWriteSubmitter {
        override suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome {
            val txn = Txn(TxnId(device.journal.size + 1L), request, State.BEGUN)
            device.journal += txn
            if (stopAfter == "begun") throw ProcessStopped()
            device.value = request.next()
            if (stopAfter == "written") throw ProcessStopped()
            txn.state = State.COMMITTED
            return ResearchWriteOutcome.Applied(txn.id, null)
        }

        override suspend fun recent(limit: Int): List<ResearchWriteRecord> = records(device, limit)
    }

    /** The write path after the restart: the start-up resolution runs first. */
    private class RestartedSubmitter(private val device: Device) : ResearchWriteSubmitter {
        init {
            device.journal.filter { it.state == State.BEGUN }.forEach { txn ->
                txn.state = when {
                    device.value.contentEquals(txn.request.next()) -> State.COMMITTED
                    device.value.contentEquals(txn.request.previous()) -> State.ABORTED
                    else -> State.FAILED
                }
            }
        }

        override suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome = error("not used")

        override suspend fun recent(limit: Int): List<ResearchWriteRecord> = records(device, limit)
    }

    private companion object {
        fun records(device: Device, limit: Int): List<ResearchWriteRecord> = device.journal.asReversed().take(limit).map { txn ->
            val outcome = when (txn.state) {
                State.BEGUN -> ResearchWriteOutcome.Pending(txn.id, "interrupted")
                State.COMMITTED -> ResearchWriteOutcome.Applied(txn.id, null)
                State.ABORTED -> ResearchWriteOutcome.Failed(txn.id, "interrupted")
                State.FAILED -> ResearchWriteOutcome.Failed(txn.id, "interrupted")
            }
            ResearchWriteRecord(txn.id, txn.request.kind, txn.request.target, 0L, outcome)
        }
    }

    private val audit = RecordingAudit()

    private suspend fun stopDuringWrite(device: Device, stopAfter: String) {
        val flow = ResearchWriteFlow(gate(), StoppingSubmitter(device, stopAfter), audit, wallMs = { 1L })
        assertFailsWith<ProcessStopped> { flow.submit(nvWrite(next = 1)) }
    }

    private suspend fun afterRestart(device: Device): List<ResearchWriteRecord> =
        ResearchWriteFlow(gate(open = false), RestartedSubmitter(device), audit, wallMs = { 2L }).recent()

    @Test
    fun aStopAfterBegunAndBeforeTheWriteAbortsAtTheNextStart() = runTest {
        val device = Device(byteArrayOf(0))

        stopDuringWrite(device, stopAfter = "begun")
        val before = ResearchWriteFlow(gate(), StoppingSubmitter(device, "begun"), audit, wallMs = { 1L }).recent()
        assertTrue(before.single().outcome is ResearchWriteOutcome.Pending, "open until the resolution runs")

        val recent = afterRestart(device)

        assertEquals(ResearchWriteOutcome.Failed(TxnId(1L), "interrupted"), recent.single().outcome)
        assertEquals(0, device.value.single().toInt(), "the modem keeps the previous value")
    }

    @Test
    fun aStopAfterTheWriteAndBeforeCommittedCommitsAtTheNextStart() = runTest {
        val device = Device(byteArrayOf(0))

        stopDuringWrite(device, stopAfter = "written")
        val recent = afterRestart(device)

        assertEquals(ResearchWriteOutcome.Applied(TxnId(1L), null), recent.single().outcome)
        assertEquals(1, device.value.single().toInt())
    }

    @Test
    fun aValueThatIsNeitherFailsTheWriteAtTheNextStartAndWritesNothingBack() = runTest {
        val device = Device(byteArrayOf(0))

        stopDuringWrite(device, stopAfter = "written")
        device.value = byteArrayOf(7)
        val recent = afterRestart(device)

        assertEquals(7, device.value.single().toInt(), "nothing is written back")
        assertEquals(ResearchWriteOutcome.Failed(TxnId(1L), "interrupted"), recent.single().outcome)
    }

    @Test
    fun theAttemptIsOnRecordEvenWhenTheProcessStops() = runTest {
        stopDuringWrite(Device(byteArrayOf(0)), stopAfter = "begun")

        assertEquals(listOf("submitted"), audit.rows.map { it.result })
        assertEquals("/nv/item_files/modem/lte/test_knob", audit.rows.single().target)
    }
}
