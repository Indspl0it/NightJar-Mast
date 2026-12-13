package dev.nightjar.mast.enforcement.restore

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.blocksChanges
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.snapshot.PutBack
import dev.nightjar.mast.enforcement.runtime.RefusalCause
import dev.nightjar.mast.enforcement.runtime.TargetLocks
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reverts committed journal records as one journalled transaction, outside the runtime's
 * preflight. A revert moves a setting back to a value that it had before a NightJar change, so no
 * signalling cap or allow-list applies to it. The action's own revert still checks
 * that the setting holds the expected value before it writes.
 *
 * A revert never replays records one by one. It works on the open chain of the setting
 * ([OpenChain]): reverting a record also reverts every newer open change of the same setting, in
 * one write, from the value that the newest record left to the previous value of the reverted
 * record. [revertChain] reverts the whole chain, to the stock value that the setting had
 * before the first open NightJar change. A setting that already has that value is not
 * written. So a chain "stock to protected, then protected to stock" never writes the protected
 * value again.
 *
 * The target value is the previous value of the net change. For an action that can read a value
 * that it cannot write ([RevertTarget]), it is the value that the action puts back instead.
 *
 * The protocol:
 * 1. Read the setting. When it already has the target value, mark the records reverted. Done.
 * 2. Begin a revert record (`revertOf` = the oldest reverted record, the values of the net change
 *    swapped, [trigger]) before any write.
 * 3. Call the action's revert with the net change, bounded by [ReverterConfig.revertTimeoutMs].
 *    The record that the action gets keeps the transaction of the oldest reverted record, so the
 *    action finds its backup, and a provider that reads the journal sees a revert of that record.
 * 4. Read the setting again. The target value commits the revert record and marks the reverted
 *    records reverted, newest first. The value before the revert (nothing written) aborts the
 *    revert record. Any other or an unknown value fails it, and the records stay committed, so a
 *    later run tries again.
 *
 * A kill between 2 and 4 leaves the revert record open. The start-up resolution then settles it
 * from the value on the device, and a later revert finds the target value and only marks the
 * records reverted. The journal steps run without cancellation, so a deadline never leaves a
 * written value without its record.
 */
class JournalReverter internal constructor(
    private val journal: JournalStore,
    private val clock: Clock,
    private val log: EnforcementLog,
    private val config: ReverterConfig = ReverterConfig.DEFAULT,
    private val ids: TxnIdSource = TxnIdSource.PROCESS,
    private val targetLocks: TargetLocks = TargetLocks(),
    private val calls: CallContext = CallContext.NONE,
) {
    /**
     * Reverts [record] with [action], together with every newer open change of the same setting.
     * While a call is active nothing is reverted (the one call rule). The open chain is read
     * after the setting lock is taken, so a change that the runtime commits just before the
     * revert is part of the chain and is not written over. It never throws, except to pass on a
     * cancellation.
     */
    suspend fun revert(record: JournalRecord, action: ActionPlugin, trigger: String): RevertOutcome {
        precheck(record, action)?.let { return it }
        return targetLocks.withLock(action, targetOf(record)) {
            val chain = readChain(record) ?: return@withLock RevertOutcome.Failed("the journal cannot be read")
            val closes = chain.value?.from(record) ?: return@withLock RevertOutcome.NotCommitted
            revertLocked(closes, action, trigger)
        }
    }

    /**
     * Reverts every open record of the setting of [chain] to the stock value of the setting, in
     * one write. While a call is active nothing is reverted (the one call rule). The chain is read
     * again after the setting lock is taken: [chain] only names the setting. A change that the
     * runtime commits between the caller's read and the lock is part of the revert. When the
     * setting has no open record any more, another revert put it back after the caller's read (a
     * committed change leaves the open state only when a revert reads back its previous value), so
     * the result is [RevertOutcome.AlreadyPrevious]. It never throws, except to pass on a
     * cancellation.
     */
    suspend fun revertChain(chain: OpenChain, action: ActionPlugin, trigger: String): RevertOutcome {
        precheck(chain.oldest, action)?.let { return it }
        if (chain.records.any { !OpenChain.isOpen(it) }) return RevertOutcome.NotCommitted
        return targetLocks.withLock(action, targetOf(chain.oldest)) {
            val fresh = readChain(chain.oldest) ?: return@withLock RevertOutcome.Failed("the journal cannot be read")
            val records = fresh.value?.records ?: return@withLock RevertOutcome.AlreadyPrevious
            revertLocked(records, action, trigger)
        }
    }

    private fun targetOf(record: JournalRecord): Target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)

    /**
     * Settles a revert record that a crash left open (`begun`), for the start-up resolution, from
     * the value on the device. It never writes, so it never applies the reverted change again:
     * - The value is the target of the revert: the revert record commits, and the reverted change
     *   and every newer open change of its setting that began before the revert are marked
     *   reverted, newest first.
     * - The value is still the value before the revert (nothing was written): the revert record
     *   aborts. The reverted change stays committed, so a later revert tries again.
     * - Any other value: the revert record fails and the value stays as it is.
     * - A value that cannot be read: the record stays open for a later try.
     *
     * It never throws, except to pass on a cancellation of the caller.
     */
    suspend fun resolveOpenRevert(revert: JournalRecord, action: ActionPlugin): TransactionOutcome {
        val original = revert.revertOf
        if (revert.state != JournalState.BEGUN || original == null) {
            return TransactionOutcome.NotStarted("The record is not an open revert.")
        }
        if (action.meta.id != revert.actionId || action.featureId != revert.featureId) {
            return TransactionOutcome.NotStarted("The record belongs to another action.")
        }
        val target = Target(revert.featureId, revert.sim ?: SimSlot.DEVICE)
        val actual = withTimeoutOrNull(config.observeTimeoutMs) { observe(action, target) } ?: ActualState.unknown(target)
        if (!actual.known) {
            return TransactionOutcome.Unresolved(revert.txnId, "$INTERRUPTED_REVERT: the value cannot be read.")
        }
        return withContext(NonCancellable) {
            when {
                actual.holds(revert.newValue, absent = revert.newValue == null) -> {
                    journal.transitionSafely(revert.txnId, JournalState.COMMITTED, readback = actual.value)
                    markReverted(closedBy(revert, original), actual)
                    TransactionOutcome.Committed(revert.txnId, actual.value)
                }
                actual.holds(revert.prevValue, absent = revert.prevAbsent) -> {
                    val reason = "$INTERRUPTED_REVERT: nothing was written."
                    journal.transitionSafely(revert.txnId, JournalState.ABORTED, abortReason = reason)
                    TransactionOutcome.Aborted(revert.txnId, reason, RefusalCause.APPLY_FAILED)
                }
                else -> {
                    val shown = if (actual.absent) "absent" else actual.value.orEmpty()
                    val reason = bounded("$INTERRUPTED_REVERT: actual=$shown")
                    journal.transitionSafely(
                        revert.txnId,
                        JournalState.FAILED,
                        readback = actual.value,
                        abortReason = reason,
                    )
                    TransactionOutcome.Failed(revert.txnId, reason)
                }
            }
        }
    }

    /**
     * The open records that a committed [revert] of [original] closes: [original] and every newer
     * open change of its setting that began before the revert, newest first. Empty when the
     * journal cannot be read; a later revert then finds the stock value and marks them.
     */
    private suspend fun closedBy(revert: JournalRecord, original: TxnId): List<JournalRecord> {
        val chain = try {
            JournalPages.chainOf(journal, ChainKey.of(revert))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("revert: the journal cannot be read to close txn ${original.toText()}.", e)
            return emptyList()
        } ?: return emptyList()
        val oldest = chain.records.firstOrNull { it.txnId == original } ?: return emptyList()
        return chain.records.filter { it.begunMs <= revert.begunMs && OpenChain.NEWEST_FIRST.compare(it, oldest) <= 0 }
    }

    private fun ActualState.holds(value: String?, absent: Boolean): Boolean =
        known && if (absent) this.absent else !this.absent && this.value == value

    private fun precheck(record: JournalRecord, action: ActionPlugin): RevertOutcome? = when {
        record.state != JournalState.COMMITTED || record.revertOf != null -> RevertOutcome.NotCommitted
        action.meta.id != record.actionId || action.featureId != record.featureId ->
            RevertOutcome.Failed("the action does not match the record")
        // The old value was not saved (it could not be read): there is nothing to put back.
        record.prevValue == null && !record.prevAbsent -> RevertOutcome.Failed("the old value was not saved")
        else -> null
    }

    /** The open chain of the setting of [record], or null when the journal cannot be read. */
    private suspend fun readChain(record: JournalRecord): Holder<OpenChain?>? = try {
        Holder(JournalPages.chainOf(journal, ChainKey.of(record)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("revert: the journal cannot be read for txn ${record.txnId.toText()}.", e)
        null
    }

    private class Holder<T>(val value: T)

    /**
     * Reverts [closes] (open records of one setting, newest first) in one write. The caller holds
     * the setting lock: a change that the runtime runs on the setting finished before the caller
     * read the chain, and no change starts in the middle of the revert.
     */
    private suspend fun revertLocked(
        closes: List<JournalRecord>,
        action: ActionPlugin,
        trigger: String,
    ): RevertOutcome {
        if (calls.blocksChanges) return RevertOutcome.SkippedForCall
        val net = reachable(OpenChain(closes).netRecord(closes), action)
        val target = Target(net.featureId, net.sim ?: SimSlot.DEVICE)
        // A read that hangs must not stop the revert: an unknown value goes on to the write.
        val before = withTimeoutOrNull(config.observeTimeoutMs) { observe(action, target) }
            ?: ActualState.unknown(target)
        if (before.isPrevious(net)) {
            return withContext(NonCancellable) {
                markReverted(closes, before)
                RevertOutcome.AlreadyPrevious
            }
        }
        val revertTxn = withContext(NonCancellable) { beginRevert(net, trigger) }
            ?: return RevertOutcome.Failed("the journal refused the revert record")
        val result = withTimeoutOrNull(config.revertTimeoutMs) { callRevert(action, net) }
        return withContext(NonCancellable) { settle(net, closes, revertTxn, action, target, result) }
    }

    /**
     * [net] with the previous value that a revert can put back. An action that can read a value
     * that it cannot write ([RevertTarget]) names the value that it writes instead. The revert
     * record, the check before the write and the read-back then use that value, so a revert that
     * puts the action back in its stock state never reads as failed. A mapping that fails or gives
     * a value that is not canonical leaves [net] as it is.
     */
    private fun reachable(net: JournalRecord, action: ActionPlugin): JournalRecord {
        val mapper = action as? RevertTarget ?: return net
        if (net.prevAbsent) return net
        val previous = net.prevValue ?: return net
        val target = try {
            mapper.revertTarget(previous)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("revert: the revert target of txn ${net.txnId.toText()} failed.", e)
            return net
        }
        if (target == previous) return net
        return try {
            net.copy(prevValue = target)
        } catch (e: IllegalArgumentException) {
            log.warn("revert: the revert target of txn ${net.txnId.toText()} is not canonical.", e)
            net
        }
    }

    private suspend fun callRevert(action: ActionPlugin, record: JournalRecord): RevertResult = try {
        // A put-back runs at once and is never refused for a missing record.
        withContext(PutBack) { action.revert(record) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("revert: txn ${record.txnId.toText()} threw.", e)
        RevertResult.Failed("revert threw ${e::class.java.simpleName}")
    }

    private suspend fun settle(
        record: JournalRecord,
        closes: List<JournalRecord>,
        revertTxn: TxnId,
        action: ActionPlugin,
        target: Target,
        result: RevertResult?,
    ): RevertOutcome {
        val after = withTimeoutOrNull(config.observeTimeoutMs) { observe(action, target) }
            ?: ActualState.unknown(target)
        val why = describe(result)
        return when {
            after.isPrevious(record) -> {
                val committed = journal.transitionSafely(
                    revertTxn,
                    JournalState.COMMITTED,
                    readback = after.value,
                )
                markReverted(closes, after)
                RevertOutcome.Reverted(revertTxn, journalOpen = !committed)
            }
            after.isNew(record) -> {
                journal.transitionSafely(
                    revertTxn,
                    JournalState.ABORTED,
                    abortReason = bounded("not reverted: $why"),
                )
                RevertOutcome.Failed(bounded(why))
            }
            else -> {
                val actual = when {
                    !after.known -> "unknown"
                    after.absent -> "absent"
                    else -> after.value.orEmpty()
                }
                journal.transitionSafely(
                    revertTxn,
                    JournalState.FAILED,
                    readback = after.value,
                    abortReason = bounded("revert failed: $why: actual=$actual"),
                )
                // Something else changed the setting after a failed change (the user, or a later
                // record): the value that the failed change wrote is gone, so it is closed.
                if (result is RevertResult.Refused && result.reason == RefuseReason.PREV_MISMATCH && after.known) {
                    closeSuperseded(closes, after)
                }
                RevertOutcome.Failed(bounded("$why: actual=$actual"))
            }
        }
    }

    private suspend fun beginRevert(record: JournalRecord, trigger: String): TxnId? {
        // Once per process: the next ID is above every ID in the journal, also with the clock set back.
        ids.seedFrom(journal, log)
        repeat(BEGIN_ATTEMPTS) {
            val id = ids.next(clock.wallMs())
            // The runtime has its own ID source, so a revert in the same millisecond as the change
            // can get the ID of the record it reverts. A record cannot revert itself: take the next ID.
            if (id == record.txnId) return@repeat
            val revert = JournalRecord(
                txnId = id,
                featureId = record.featureId,
                actionId = record.actionId,
                mechanism = record.mechanism,
                target = record.target,
                sim = record.sim,
                prevValue = record.newValue,
                prevAbsent = record.newValue == null,
                newValue = if (record.prevAbsent) null else record.prevValue,
                state = JournalState.BEGUN,
                trigger = trigger,
                revertOf = record.txnId,
                begunMs = clock.wallMs(),
            )
            val begun = try {
                journal.begin(revert)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("revert: the revert record of txn ${record.txnId.toText()} failed.", e)
                return null
            }
            // False also means a repeated ID: another source used it in the same millisecond.
            if (begun) return id
        }
        return null
    }

    /**
     * Marks [records] reverted, newest first. A stop in the middle leaves the oldest records open,
     * so the stock value of the chain stays the previous value of its oldest record.
     */
    private suspend fun markReverted(records: List<JournalRecord>, actual: ActualState) {
        for (record in records) {
            journal.transitionSafely(record.txnId, JournalState.REVERTED, readback = actual.value)
        }
    }

    /** Marks the records of [records] that began as failed changes reverted. Committed records stay open. */
    private suspend fun closeSuperseded(records: List<JournalRecord>, actual: ActualState) {
        for (record in records) {
            if (OpenChain.isFailedChange(record)) {
                journal.transitionSafely(record.txnId, JournalState.REVERTED, readback = actual.value)
            }
        }
    }

    private suspend fun JournalStore.transitionSafely(
        txn: TxnId,
        state: JournalState,
        readback: String? = null,
        abortReason: String? = null,
    ): Boolean = try {
        transition(txn, state, clock.wallMs(), readback, abortReason)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("revert: txn ${txn.toText()} could not move to ${state.key}.", e)
        false
    }

    private suspend fun observe(action: ActionPlugin, target: Target): ActualState = try {
        val state = action.observe(target)
        if (state.target == target) state else ActualState.unknown(target)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ActualState.unknown(target)
    }

    private fun ActualState.isPrevious(record: JournalRecord): Boolean =
        known && if (record.prevAbsent) absent else !absent && value == record.prevValue

    private fun ActualState.isNew(record: JournalRecord): Boolean =
        known && if (record.newValue == null) absent else !absent && value == record.newValue

    private fun describe(result: RevertResult?): String = when (result) {
        null -> "timed out"
        is RevertResult.Reverted -> "reverted"
        is RevertResult.NothingToRevert -> "nothing to revert"
        is RevertResult.Refused -> "refused ${result.reason.name.lowercase()}"
        is RevertResult.Failed -> "failed"
        is RevertResult.Uncertain -> "uncertain"
        RevertResult.Unsupported -> "unsupported"
    }

    private fun bounded(text: String): String = text.take(MAX_REASON)

    private companion object {
        const val BEGIN_ATTEMPTS: Int = 8
        const val MAX_REASON: Int = 240
        const val INTERRUPTED_REVERT: String = "interrupted revert"
    }
}

/**
 * The limits of one revert.
 *
 * @property revertTimeoutMs the longest wait for the action's revert.
 * @property observeTimeoutMs the longest wait for the read-back after it.
 */
data class ReverterConfig(val revertTimeoutMs: Long, val observeTimeoutMs: Long) {
    init {
        require(revertTimeoutMs in 1..MAX_TIMEOUT_MS) { "The revert timeout must be 1 to $MAX_TIMEOUT_MS ms." }
        require(observeTimeoutMs in 1..MAX_TIMEOUT_MS) { "The read timeout must be 1 to $MAX_TIMEOUT_MS ms." }
    }

    companion object {
        private const val MAX_TIMEOUT_MS: Long = 60_000L

        /** Limits for a revert: 10 s for the write, 3 s for the read-back. */
        val DEFAULT: ReverterConfig = ReverterConfig(revertTimeoutMs = 10_000L, observeTimeoutMs = 3_000L)
    }
}

/** How one revert ended. */
sealed interface RevertOutcome {
    /** The record was not committed (already reverted, aborted, failed or open). Nothing was done. */
    data object NotCommitted : RevertOutcome

    /** The setting already had the previous value. The record is now marked reverted. */
    data object AlreadyPrevious : RevertOutcome

    /**
     * The setting is back at the previous value. [journalOpen] is true when the revert record could
     * not be committed; the start-up resolution settles it.
     */
    data class Reverted(val revertTxn: TxnId, val journalOpen: Boolean = false) : RevertOutcome

    /** A call is active, so nothing was reverted. The original record stays committed. */
    data object SkippedForCall : RevertOutcome

    /** The setting is not back at the previous value. The original record stays committed. */
    data class Failed(val reason: String) : RevertOutcome

    /** True when the setting holds the previous value now. */
    val succeeded: Boolean
        get() = this is AlreadyPrevious || this is Reverted
}
