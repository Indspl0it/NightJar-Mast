package dev.nightjar.mast.research.celllock

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.research.write.AttemptResult
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteAudit
import dev.nightjar.mast.research.write.ResearchWriteAuditEntry
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteText
import dev.nightjar.mast.research.write.WriteGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * One lock or removal, in four steps:
 *
 * 1. Write the `research_audit` row of the attempt (result "submitted"), so that an attempt is on
 *    record even when the app stops during the send.
 * 2. Ask the [WriteGate] again. A closed gate (research mode off) refuses and sends nothing.
 * 3. Send to [port]. A phone without a port gets [ResearchWriteOutcome.NotAvailable].
 * 4. Write the audit row of the result, linked to the journal transaction.
 *
 * Steps 3 and 4 do not stop when the caller is cancelled after step 3 starts. An audit row that
 * cannot be stored does not stop the send; [AttemptResult.audited] says so.
 */
class CellLockFlow(
    private val gate: WriteGate,
    private val port: CellBandLockPort?,
    private val audit: ResearchWriteAudit?,
    private val wallMs: () -> Long,
) {
    /** Locks. See the class description. */
    suspend fun lock(request: CellLockRequest): AttemptResult =
        run(CellLockAction.LOCK, request.target) { it.lock(request) }

    /** Removes the lock of [netType] on [sim]. See the class description. */
    suspend fun unlock(sim: Int, netType: LockNetType): AttemptResult =
        run(CellLockAction.UNLOCK, unlockTarget(sim, netType)) { it.unlock(sim, netType) }

    private suspend fun run(
        action: CellLockAction,
        target: String,
        send: suspend (CellBandLockPort) -> ResearchWriteOutcome,
    ): AttemptResult {
        var audited = record(action, target, null, ResearchWriteText.RESULT_SUBMITTED)
        if (!gate.isOpen()) {
            val refused = ResearchWriteOutcome.Refused(RefusalReason.LOCKED, "")
            logFailure(action, refused)
            audited = record(action, target, null, ResearchWriteText.auditResult(refused)) && audited
            return AttemptResult(refused, audited)
        }
        val bound = port
        if (bound == null) {
            val outcome = ResearchWriteOutcome.NotAvailable
            logFailure(action, outcome)
            audited = record(action, target, null, ResearchWriteText.auditResult(outcome)) && audited
            return AttemptResult(outcome, audited)
        }
        val outcome = withContext(NonCancellable) { clean(guarded(bound, send)) }
        logFailure(action, outcome)
        val resultAudited = withContext(NonCancellable) {
            record(action, target, outcome.txn?.toText(), ResearchWriteText.auditResult(outcome))
        }
        return AttemptResult(outcome, audited && resultAudited)
    }

    /** The port must not throw. When it does, the journal can still hold the transaction, so the result is not known. */
    private suspend fun guarded(
        bound: CellBandLockPort,
        send: suspend (CellBandLockPort) -> ResearchWriteOutcome,
    ): ResearchWriteOutcome = try {
        send(bound)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The cell and band lock port threw ${e.javaClass.simpleName}.", e)
        ResearchWriteOutcome.Failed(txn = null, error = ResearchWriteText.clean(e.javaClass.simpleName))
    }

    /** One log line for a lock change that did not apply, with the cause and no values. */
    private fun logFailure(action: CellLockAction, outcome: ResearchWriteOutcome) {
        val cause = when (outcome) {
            is ResearchWriteOutcome.Refused -> "refused (${outcome.reason}) ${outcome.detail}"
            is ResearchWriteOutcome.Failed -> "failed: ${outcome.error}"
            ResearchWriteOutcome.NotAvailable -> "not available"
            is ResearchWriteOutcome.Pending -> "pending: ${outcome.detail}"
            is ResearchWriteOutcome.Applied -> return
        }
        NjLog.w(TAG, "Cell and band lock ${action.auditAction}: $cause.")
    }

    private fun clean(outcome: ResearchWriteOutcome): ResearchWriteOutcome = when (outcome) {
        is ResearchWriteOutcome.Refused -> outcome.copy(detail = ResearchWriteText.clean(outcome.detail))
        is ResearchWriteOutcome.Applied -> outcome.copy(readBack = outcome.readBack?.let(ResearchWriteText::clean))
        is ResearchWriteOutcome.Failed -> outcome.copy(error = ResearchWriteText.clean(outcome.error))
        is ResearchWriteOutcome.Pending -> outcome.copy(detail = ResearchWriteText.clean(outcome.detail))
        ResearchWriteOutcome.NotAvailable -> outcome
    }

    /** Stores one audit row. False when there is no audit table or the row cannot be stored. */
    private suspend fun record(action: CellLockAction, target: String, txn: String?, result: String): Boolean {
        val sink = audit ?: return false
        return try {
            sink.record(
                ResearchWriteAuditEntry(
                    tsMs = wallMs(),
                    tool = AUDIT_TOOL,
                    action = action.auditAction,
                    target = target,
                    journalTxn = txn,
                    result = result,
                ),
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        /** The audit tool name of the cell and band lock. */
        const val AUDIT_TOOL: String = "cell_band_lock"
        private const val TAG = "NightJarResearch"
    }
}
