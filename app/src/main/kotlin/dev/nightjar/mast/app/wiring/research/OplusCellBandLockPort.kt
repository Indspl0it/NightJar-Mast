package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import dev.nightjar.mast.oem.oplus.ril.LockCellRequest
import dev.nightjar.mast.oem.oplus.ril.OplusRilCapabilities
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.ril.RilRefusal
import dev.nightjar.mast.oem.oplus.ril.RilResult
import dev.nightjar.mast.research.celllock.CellBandLockPort
import dev.nightjar.mast.research.celllock.CellLockRequest
import dev.nightjar.mast.research.celllock.LockNetType
import dev.nightjar.mast.research.celllock.unlockTarget
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteRequest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import nightjar.contract.v1.NetType

/**
 * The cell and band lock of the Research tool, over the OPLUS RIL primitives.
 *
 * One lock or one removal is one journal transaction with the trigger "research", so Restore
 * everything and the start-up resolution skip it. The record has no previous value (the OEM service
 * cannot read a lock) and no read-back. The steps:
 *
 * 1. Begin the record, with the lock arguments as the new value, before anything is sent.
 * 2. Send through [primitives]. The primitives check the allow-list, the argument ranges, the SIM
 *    slot and, for a lock, the capability. A removal does not need the capability.
 * 3. Settle the record. A modem answer of 0 commits it. Another answer fails it. A refusal or a call
 *    that was not sent aborts it. A call with an unknown result fails it with the reason
 *    "outcome_unknown", because nothing settles a research record later.
 *
 * A send runs to its end even when the caller is cancelled after the record began, so no cancel
 * leaves a half-settled record. The write is not repaired or retried. A lock is never put back
 * automatically.
 *
 * @param ids The process transaction ID source. The port seeds it from the journal before the first
 *   send, as the runtime and the reverters do.
 */
class OplusCellBandLockPort(
    private val primitives: OplusRilPrimitives,
    capabilities: CapabilityRegistry,
    private val journal: JournalStore,
    private val log: EnforcementLog,
    private val ids: TxnIdSource = TxnIdSource.PROCESS,
    private val wallMs: () -> Long = System::currentTimeMillis,
) : CellBandLockPort {

    override val lockAvailable: Flow<Boolean> = capabilities.availability
        .map { all -> all[OplusRilCapabilities.LOCK_CELL]?.status == AvailabilityStatus.AVAILABLE }
        .distinctUntilChanged()

    override suspend fun lock(request: CellLockRequest): ResearchWriteOutcome = withContext(NonCancellable) {
        submit(request.target, request.sim, encode(request)) { txn ->
            primitives.lockCellAndBand(SimSlot(request.sim), primitiveRequest(request), txn)
        }
    }

    override suspend fun unlock(sim: Int, netType: LockNetType): ResearchWriteOutcome = withContext(NonCancellable) {
        submit(unlockTarget(sim, netType), sim, newValue = null) { txn ->
            primitives.unlockCellAndBand(SimSlot(sim), contractNetType(netType), txn)
        }
    }

    private suspend fun submit(
        target: String,
        sim: Int,
        newValue: ByteArray?,
        send: suspend (TxnId) -> RilResult,
    ): ResearchWriteOutcome {
        ids.seedFrom(journal, log)
        val txn = begin(target, sim, newValue) ?: return ResearchWriteOutcome.Failed(txn = null, error = ERROR_JOURNAL)
        return settle(txn, send(txn))
    }

    private suspend fun begin(target: String, sim: Int, newValue: ByteArray?): TxnId? {
        // One try. A journal that refuses the record is reported, with no second try.
        val now = wallMs()
        val txn = ids.next(now)
        val record = JournalRecord(
            txnId = txn,
            featureId = FEATURE_ID,
            actionId = ACTION_ID,
            mechanism = MECHANISM,
            target = target,
            sim = SimSlot(sim),
            prevAbsent = true,
            newValue = newValue?.toHex(),
            state = JournalState.BEGUN,
            trigger = ResearchWriteRequest.TRIGGER,
            begunMs = now,
        )
        return if (journal.begin(record)) txn else null
    }

    private suspend fun settle(txn: TxnId, result: RilResult): ResearchWriteOutcome = when (result) {
        is RilResult.Done -> if (result.succeeded) {
            journal.transition(txn, JournalState.COMMITTED, wallMs())
            ResearchWriteOutcome.Applied(txn, readBack = null)
        } else {
            val code = "$REASON_MODEM_ANSWER${result.resultCode}"
            journal.transition(txn, JournalState.FAILED, wallMs(), abortReason = code)
            ResearchWriteOutcome.Failed(txn, code)
        }
        is RilResult.Refused -> {
            val reason = result.reason.name.lowercase()
            journal.transition(txn, JournalState.ABORTED, wallMs(), abortReason = reason)
            if (result.reason == RilRefusal.CAPABILITY_UNAVAILABLE) {
                ResearchWriteOutcome.NotAvailable
            } else {
                ResearchWriteOutcome.Refused(RefusalReason.OTHER, "$reason: ${result.detail}", txn)
            }
        }
        is RilResult.Invalid -> {
            journal.transition(txn, JournalState.ABORTED, wallMs(), abortReason = "$REASON_INVALID${result.reason}")
            ResearchWriteOutcome.Refused(RefusalReason.OTHER, "$REASON_INVALID${result.reason}", txn)
        }
        is RilResult.NotSent -> {
            val reason = "$REASON_NOT_SENT${result.reason}"
            journal.transition(txn, JournalState.ABORTED, wallMs(), abortReason = reason)
            ResearchWriteOutcome.Failed(txn, reason)
        }
        // The call may have reached the modem, so the result is not known. A research record has
        // no revert and the start-up resolution skips it, so the record is closed now as failed
        // with the reason "outcome_unknown". The screen still says that the result is not known.
        is RilResult.Uncertain -> {
            journal.transition(txn, JournalState.FAILED, wallMs(), abortReason = REASON_OUTCOME_UNKNOWN)
            ResearchWriteOutcome.Pending(txn, result.detail)
        }
    }

    companion object {
        /** The journal feature of a cell lock. It differs from the feature of a raw research write. */
        const val FEATURE_ID: String = "research_cell_lock"
        const val ACTION_ID: String = "research_cell_band_lock"
        const val MECHANISM: String = "hook"

        const val ERROR_JOURNAL: String = "journal_refused"
        const val REASON_OUTCOME_UNKNOWN: String = "outcome_unknown"
        private const val REASON_MODEM_ANSWER: String = "modem_answered_"
        private const val REASON_INVALID: String = "invalid_"
        private const val REASON_NOT_SENT: String = "not_sent:"

        /** The contract network type of [netType]. The OPLUS codec maps both NR types to one code. */
        fun contractNetType(netType: LockNetType): NetType = when (netType) {
            LockNetType.LTE -> NetType.NET_TYPE_LTE
            LockNetType.NR -> NetType.NET_TYPE_NR_SA
        }

        /** The primitive request of [request]. */
        fun primitiveRequest(request: CellLockRequest): LockCellRequest = LockCellRequest(
            netType = contractNetType(request.netType),
            arfcn = request.arfcn,
            pci = request.pci,
            scs = request.scs,
            band = request.band,
            lockMode = request.lockMode,
            enforce = request.enforce,
            enableGsm1900 = request.enableGsm1900,
        )

        /**
         * The lock arguments as bytes for the journal record: network type (1), channel number (4),
         * physical cell ID (2), band (2), SCS code (1), lock mode (1), flags (1: enforce 1, GSM 1900 2).
         * Fields are big endian. The bounds of the form keep every field in its width.
         */
        fun encode(request: CellLockRequest): ByteArray {
            val out = ByteArray(ENCODED_SIZE)
            out[0] = request.netType.ordinal.toByte()
            for (i in 0 until 4) out[1 + i] = (request.arfcn ushr (24 - 8 * i)).toByte()
            out[5] = (request.pci ushr 8).toByte()
            out[6] = request.pci.toByte()
            out[7] = (request.band ushr 8).toByte()
            out[8] = request.band.toByte()
            out[9] = request.scs.toByte()
            out[10] = request.lockMode.toByte()
            out[11] = ((if (request.enforce) 1 else 0) or (if (request.enableGsm1900) 2 else 0)).toByte()
            return out
        }

        private const val ENCODED_SIZE: Int = 12
        private const val HEX_DIGITS = "0123456789abcdef"

        private fun ByteArray.toHex(): String {
            val out = StringBuilder(size * 2)
            for (byte in this) {
                val value = byte.toInt() and 0xFF
                out.append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
            }
            return out.toString()
        }
    }
}
