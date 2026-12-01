package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeCapabilityRegistry
import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import dev.nightjar.mast.oem.oplus.ril.OplusRilCapabilities
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioArgs
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioChannel
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioReply
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioRequest
import dev.nightjar.mast.research.celllock.CellLockRequest
import dev.nightjar.mast.research.celllock.LockNetType
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OplusCellBandLockPortTest {
    private val log = object : EnforcementLog {
        override fun warn(message: String, error: Throwable?) = Unit
    }

    private class FakeChannel : SubsysRadioChannel {
        val requests = mutableListOf<SubsysRadioRequest>()

        @Volatile var reply: SubsysRadioReply = SubsysRadioReply.Answered(0)

        override suspend fun call(request: SubsysRadioRequest): SubsysRadioReply {
            requests += request
            return reply
        }
    }

    private val channel = FakeChannel()
    private val journal = FakeJournalStore(clockMs = { 1_000L })
    private val registry = FakeCapabilityRegistry().apply {
        set(OplusRilCapabilities.LOCK_CELL, Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED))
    }

    private fun port(ids: TxnIdSource = TxnIdSource()) = OplusCellBandLockPort(
        primitives = OplusRilPrimitives(channel, registry),
        capabilities = registry,
        journal = journal,
        log = log,
        ids = ids,
        wallMs = { 2_000L },
    )

    private fun request(sim: Int = 0) =
        CellLockRequest(sim = sim, netType = LockNetType.LTE, arfcn = 1300, pci = 123, band = 3, lockMode = 1, enforce = true)

    private suspend fun onlyRecord(): JournalRecord = journal.newestFirst(10).single()

    @Test
    fun `a lock is sent by name with the journal transaction and commits the record`() = runTest {
        val outcome = port().lock(request(sim = 1))

        val sent = channel.requests.single()
        assertThat(sent.methodName).isEqualTo("lockCellAndBand")
        assertThat(sent.service).isEqualTo("slot2")
        assertThat(sent.args).isEqualTo(
            SubsysRadioArgs.LockCell(
                netCode = 1,
                arfcn = 1300,
                pci = 123,
                scs = 0,
                band = 3,
                enableGsm1900 = 0,
                lockMode = 1,
                enforce = true,
            ),
        )
        val record = onlyRecord()
        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Applied(record.txnId, readBack = null))
        assertThat(sent.txn).isEqualTo(record.txnId)
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
        assertThat(record.target).isEqualTo("sim2/lte/arfcn1300/pci123")
    }

    @Test
    fun `the record is a research record that Restore everything skips`() = runTest {
        port().lock(request())

        val record = onlyRecord()
        assertThat(record.trigger).isEqualTo(RestoreEverything.RESEARCH_TRIGGER)
        assertThat(record.featureId).isEqualTo(OplusCellBandLockPort.FEATURE_ID)
        // The feature differs from the raw research write, so the list of NV writes does not show a lock.
        assertThat(record.featureId).isNotEqualTo(GuardedResearchWriteSubmitter.FEATURE_ID)
        assertThat(record.prevAbsent).isTrue()
        assertThat(record.prevValue).isNull()
        assertThat(record.revertOf).isNull()
        assertThat(record.sim?.index).isEqualTo(0)
    }

    @Test
    fun `the record keeps the lock arguments as bytes`() {
        val bytes = OplusCellBandLockPort.encode(
            CellLockRequest(
                sim = 0,
                netType = LockNetType.NR,
                arfcn = 3_279_165,
                pci = 1_007,
                band = 1_023,
                scs = 1,
                lockMode = 255,
                enforce = true,
                enableGsm1900 = true,
            ),
        )

        assertThat(bytes.map { it.toInt() and 0xFF }).containsExactly(
            1, 0x00, 0x32, 0x09, 0x3D, 0x03, 0xEF, 0x03, 0xFF, 1, 255, 3,
        ).inOrder()
    }

    @Test
    fun `a removal sends unlockCellAndBand and keeps no new value`() = runTest {
        val outcome = port().unlock(sim = 0, netType = LockNetType.NR)

        val sent = channel.requests.single()
        assertThat(sent.methodName).isEqualTo("unlockCellAndBand")
        assertThat(sent.args).isEqualTo(SubsysRadioArgs.UnlockCell(netCode = 2))
        assertThat(outcome).isInstanceOf(ResearchWriteOutcome.Applied::class.java)
        val record = onlyRecord()
        assertThat(record.newValue).isNull()
        assertThat(record.target).isEqualTo("sim1/nr")
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun `a removal does not need the lock capability`() = runTest {
        registry.set(
            OplusRilCapabilities.LOCK_CELL,
            Availability(AvailabilityStatus.UNAVAILABLE, "needs_lsposed", null, AvailabilityConfidence.PROBED),
        )

        val outcome = port().unlock(sim = 0, netType = LockNetType.LTE)

        assertThat(outcome).isInstanceOf(ResearchWriteOutcome.Applied::class.java)
        assertThat(channel.requests).hasSize(1)
    }

    @Test
    fun `a lock without the capability sends nothing and aborts the record`() = runTest {
        registry.set(
            OplusRilCapabilities.LOCK_CELL,
            Availability(AvailabilityStatus.UNAVAILABLE, "needs_lsposed", null, AvailabilityConfidence.PROBED),
        )

        val outcome = port().lock(request())

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.NotAvailable)
        assertThat(channel.requests).isEmpty()
        val record = onlyRecord()
        assertThat(record.state).isEqualTo(JournalState.ABORTED)
        assertThat(record.abortReason).isEqualTo("capability_unavailable")
    }

    @Test
    fun `an answer other than zero fails the record and shows the code`() = runTest {
        channel.reply = SubsysRadioReply.Answered(-22)

        val outcome = port().lock(request())

        val record = onlyRecord()
        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(record.txnId, "modem_answered_-22"))
        assertThat(record.state).isEqualTo(JournalState.FAILED)
        assertThat(record.abortReason).isEqualTo("modem_answered_-22")
    }

    @Test
    fun `a call that the hook did not send aborts the record`() = runTest {
        channel.reply = SubsysRadioReply.NotSent("no_hook")

        val outcome = port().lock(request())

        val record = onlyRecord()
        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(record.txnId, "not_sent:no_hook"))
        assertThat(record.state).isEqualTo(JournalState.ABORTED)
        assertThat(record.abortReason).isEqualTo("not_sent:no_hook")
    }

    @Test
    fun `a call with an unknown result closes the record as failed and reports the result as unknown`() = runTest {
        channel.reply = SubsysRadioReply.Failed("binder died")

        val outcome = port().lock(request())

        val record = onlyRecord()
        assertThat(outcome).isInstanceOf(ResearchWriteOutcome.Pending::class.java)
        assertThat((outcome as ResearchWriteOutcome.Pending).txn).isEqualTo(record.txnId)
        assertThat(record.state).isEqualTo(JournalState.FAILED)
        assertThat(record.abortReason).isEqualTo(OplusCellBandLockPort.REASON_OUTCOME_UNKNOWN)
    }

    @Test
    fun `a journal that refuses the record sends nothing`() = runTest {
        val refusing = object : JournalStore by journal {
            override suspend fun begin(record: JournalRecord): Boolean = false
        }
        val port = OplusCellBandLockPort(
            primitives = OplusRilPrimitives(channel, registry),
            capabilities = registry,
            journal = refusing,
            log = log,
            ids = TxnIdSource(),
            wallMs = { 2_000L },
        )

        val outcome = port.lock(request())

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(txn = null, error = OplusCellBandLockPort.ERROR_JOURNAL))
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `the first send after a restart takes an ID above every ID in the journal`() = runTest {
        val ids = TxnIdSource()
        val high = TxnId(ids.next(2_000L).value + 5_000_000L)
        journal.begin(
            JournalRecord(
                txnId = high,
                featureId = "x",
                actionId = "y",
                mechanism = "hook",
                target = "t",
                state = JournalState.BEGUN,
                trigger = "user",
                begunMs = 1L,
            ),
        )

        val outcome = port(TxnIdSource()).lock(request())

        assertThat((outcome as ResearchWriteOutcome.Applied).txn.value).isGreaterThan(high.value)
    }

    @Test
    fun `lock available follows the capability`() = runTest {
        val port = port()
        assertThat(port.lockAvailable.first()).isTrue()

        registry.set(
            OplusRilCapabilities.LOCK_CELL,
            Availability(AvailabilityStatus.DEGRADED, "partial", null, AvailabilityConfidence.PROBED),
        )
        assertThat(port.lockAvailable.first()).isFalse()

        registry.set(
            OplusRilCapabilities.LOCK_CELL,
            Availability(AvailabilityStatus.UNAVAILABLE, "needs_lsposed", null, AvailabilityConfidence.PROBED),
        )
        assertThat(port.lockAvailable.first()).isFalse()
    }
}
