package dev.nightjar.mast.research.write

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The only gate of a research write: research mode is on and a verified backup exists. It is read
 * again for each write, just before the write goes out.
 */
fun interface WriteGate {
    /** True when a write can go out now. */
    suspend fun isOpen(): Boolean
}

/** One research write attempt: the outcome and whether both audit rows were stored. */
data class AttemptResult(val outcome: ResearchWriteOutcome, val audited: Boolean)

/**
 * The steps of one research write:
 *
 * 1. Write the `research_audit` row of the attempt (result "submitted"), so that an attempt is on
 *    record even when the app stops during the write.
 * 2. Ask the [WriteGate] again. A closed gate refuses the write and sends nothing.
 * 3. Send the write to [submitter]: one journal transaction, trigger "research".
 * 4. Write the audit row of the result, linked to the journal transaction.
 *
 * Steps 3 and 4 do not stop when the caller is cancelled after step 3 starts, so the result row is
 * written for every write that ran. When the process stops during step 3, the journal resolution
 * at the next start settles the transaction and [recent] shows the result.
 *
 * An audit row that cannot be stored does not stop the write; [AttemptResult.audited] says so.
 */
class ResearchWriteFlow(
    private val gate: WriteGate,
    private val submitter: ResearchWriteSubmitter?,
    private val audit: ResearchWriteAudit?,
    private val wallMs: () -> Long,
) {
    suspend fun submit(request: ResearchWriteRequest): AttemptResult {
        var audited = record(request, null, ResearchWriteText.RESULT_SUBMITTED)
        if (!gate.isOpen()) {
            val refused = ResearchWriteOutcome.Refused(RefusalReason.LOCKED, "")
            audited = record(request, null, ResearchWriteText.auditResult(refused)) && audited
            return AttemptResult(refused, audited)
        }
        val port = submitter
        if (port == null) {
            val outcome = ResearchWriteOutcome.NotAvailable
            audited = record(request, null, ResearchWriteText.auditResult(outcome)) && audited
            return AttemptResult(outcome, audited)
        }
        val outcome = withContext(NonCancellable) { send(port, request) }
        val resultAudited = withContext(NonCancellable) {
            record(request, outcome.txn?.toText(), ResearchWriteText.auditResult(outcome))
        }
        return AttemptResult(outcome, audited && resultAudited)
    }

    /** The newest research writes in the journal, or an empty list when they cannot be read. */
    suspend fun recent(limit: Int = RECENT_LIMIT): List<ResearchWriteRecord> {
        val port = submitter ?: return emptyList()
        return try {
            port.recent(limit.coerceIn(1, RECENT_LIMIT)).take(RECENT_LIMIT)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun send(port: ResearchWriteSubmitter, request: ResearchWriteRequest): ResearchWriteOutcome = try {
        clean(port.submit(request))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The submitter must not throw. When it does, the journal still holds the transaction, so
        // the result is not known.
        ResearchWriteOutcome.Failed(txn = null, error = ResearchWriteText.clean(e.javaClass.simpleName))
    }

    private fun clean(outcome: ResearchWriteOutcome): ResearchWriteOutcome = when (outcome) {
        is ResearchWriteOutcome.Refused -> outcome.copy(detail = ResearchWriteText.clean(outcome.detail))
        is ResearchWriteOutcome.Applied -> outcome.copy(readBack = outcome.readBack?.let(ResearchWriteText::clean))
        is ResearchWriteOutcome.Failed -> outcome.copy(error = ResearchWriteText.clean(outcome.error))
        is ResearchWriteOutcome.Pending -> outcome.copy(detail = ResearchWriteText.clean(outcome.detail))
        ResearchWriteOutcome.NotAvailable -> outcome
    }

    /** Stores one audit row. False when there is no audit table or the row cannot be stored. */
    private suspend fun record(request: ResearchWriteRequest, txn: String?, result: String): Boolean {
        val port = audit ?: return false
        return try {
            port.record(
                ResearchWriteAuditEntry(
                    tsMs = wallMs(),
                    tool = ResearchWriteText.AUDIT_TOOL,
                    action = request.kind.auditAction,
                    target = request.target,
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
        /** The most recent writes that the write step lists. */
        const val RECENT_LIMIT: Int = 20
    }
}
