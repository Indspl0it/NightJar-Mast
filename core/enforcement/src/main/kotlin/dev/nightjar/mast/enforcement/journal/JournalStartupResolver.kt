package dev.nightjar.mast.enforcement.journal

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.blocksChanges
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.restore.JournalReverter
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.TargetLocks
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Settles, at app start, every journal transaction that a crash or a power loss left open
 * (`begun`). For each one it finds the action by its plug-in ID.
 * - A forward change goes to [EnforcementRuntime.resolve], which reads the setting and then
 *   commits, aborts, or marks the record `failed(interrupted)` and reports it. It writes nothing
 *   back.
 * - A revert record goes to [JournalReverter.resolveOpenRevert], which only reads: it commits the
 *   revert when the value is back, aborts it when nothing was written, and otherwise fails it and
 *   leaves the value. It never reverts a revert, so it never applies a protection again.
 * - A risky change that is committed but whose value is back at its previous value (a kill came
 *   after its revert and before the journal write) is marked `reverted`. Nothing is written.
 *
 * Only crash leftovers are settled, never a live transaction. Each record is settled while the
 * resolver holds the lock of its setting ([TargetLocks]), and the record is read again under that
 * lock. The runtime and the journal reverter hold the same lock from their begin record to their
 * last journal step, so a record that is still open under the lock is either from before this
 * process started or one that this process left open (for example, the journal did not take the
 * last step). A record that its own transaction settled while the resolver waited for the lock is
 * left alone: a live revert is never marked aborted, and a failed change gets no second
 * "interrupted" notice. Wall-clock times do not decide this, because the clock can be set back.
 *
 * A research write is never settled: it has no restore, and its value is not a setting that the
 * resolver can read. It is not counted as open either.
 *
 * While a call is active ([CallContext]) nothing is settled (the one call rule): the records stay
 * open, and the end of the call starts one more pass. This also holds when the app starts during
 * a call.
 *
 * A record stays open when its setting cannot be read, when no bound action has its ID, or when
 * the journal cannot be read. The resolver then waits, with no timer, until something changed:
 * [retry] is called, [retryTriggers] emits (for example the bridge came up), or a call ends. Then
 * it makes one more pass. It keeps waiting after a complete pass too, because a later change can
 * be left open (for example when the bridge goes away during it), and one pass runs for each
 * event. One pass goes through every open record, a page of [ResolverConfig.maxPerPass] at a time.
 * An open record never refuses a new change to the same setting.
 *
 * The app calls [start] once from its start-up, before it starts any policy work. The resolver
 * only reads the journal and calls the runtime: it never writes to the modem itself.
 */
@Singleton
class JournalStartupResolver internal constructor(
    private val journal: JournalStore,
    private val runtime: EnforcementRuntime,
    actions: Set<ActionPlugin>,
    private val log: EnforcementLog,
    private val config: ResolverConfig,
    private val reverter: JournalReverter = JournalReverter(journal, WallClock, log),
    private val clock: Clock = WallClock,
    private val retryTriggers: Flow<Unit> = emptyFlow(),
    private val targetLocks: TargetLocks = TargetLocks(),
    private val calls: CallContext = CallContext.NONE,
) {
    @Inject
    constructor(
        journal: JournalStore,
        runtime: EnforcementRuntime,
        actions: Set<@JvmSuppressWildcards ActionPlugin>,
        clock: Clock,
        log: AndroidEnforcementLog,
        targetLocks: TargetLocks,
        calls: CallContext,
    ) : this(
        journal = journal,
        runtime = runtime,
        actions = actions,
        log = log,
        config = ResolverConfig.DEFAULT,
        reverter = JournalReverter(journal, clock, log, targetLocks = targetLocks, calls = calls),
        clock = clock,
        targetLocks = targetLocks,
        calls = calls,
    )

    /** Without the platform clock: the journal times of settled reverts use the system clock. */
    constructor(
        journal: JournalStore,
        runtime: EnforcementRuntime,
        actions: Set<@JvmSuppressWildcards ActionPlugin>,
        log: AndroidEnforcementLog,
    ) : this(journal, runtime, actions, log, ResolverConfig.DEFAULT)

    private val byId: Map<String, ActionPlugin> = actions.associateBy { it.meta.id }
    private val passMutex = Mutex()
    private val stateFlow = MutableStateFlow<ResolutionState>(ResolutionState.NotStarted)
    private val firstPassFlow = MutableStateFlow(false)
    private var job: Job? = null
    private val retries = Channel<Unit>(Channel.CONFLATED)

    /** Where the start-up resolution is. */
    val state: StateFlow<ResolutionState> = stateFlow.asStateFlow()

    /** True after the first pass that could read the journal. Before that no change may start. */
    val firstPassDone: StateFlow<Boolean> = firstPassFlow.asStateFlow()

    /**
     * Starts the resolution in [scope], with the retries. A second call while a run is active, or
     * after the first one, returns the same job.
     */
    @Synchronized
    fun start(scope: CoroutineScope): Job {
        job?.let { return it }
        return scope.launch { runWithRetries() }.also { job = it }
    }

    /** Asks for one more pass now, when the resolver waits for a change. For example after the bridge came up. */
    fun retry() {
        retries.trySend(Unit)
    }

    /** One pass over the open records. It never throws, except when the caller is cancelled. */
    suspend fun resolveOnce(): ResolutionReport = passMutex.withLock { pass() }

    private suspend fun runWithRetries() = coroutineScope {
        launch { retryTriggers.collect { retries.trySend(Unit) } }
        // Records that a call kept open are settled when the call ends.
        launch { calls.ended.collect { retries.trySend(Unit) } }
        while (true) {
            val report = resolveOnce()
            stateFlow.value = if (report.complete) ResolutionState.Done(report) else ResolutionState.Waiting(report)
            // A call that ended during the pass, before its end event could be seen: one more pass now.
            if (report.open.any { it.reason == CallContext.NO_CHANGE_DURING_CALL } && !calls.blocksChanges) {
                retries.trySend(Unit)
            }
            // The next pass waits for an event, also after a complete one: a change that a later
            // event leaves open must be settled when the bridge is back.
            retries.receive()
        }
    }

    private suspend fun pass(): ResolutionReport {
        stateFlow.value = ResolutionState.Running
        val open = try {
            journal.unresolved()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("journal: the open records cannot be read.", e)
            return ResolutionReport.readFailed()
        }
        // Before any change may start: new transaction IDs go above every ID in the journal.
        TxnIdSource.PROCESS.seedFrom(journal, log)
        firstPassFlow.value = true
        var committed = 0
        var aborted = 0
        var failed = 0
        var reverted = 0
        val left = mutableListOf<OpenRecord>()
        // Pages of open records, in one pass. A record that stays open is not tried again in the
        // same pass, so each page has new records only and the loop ends.
        val tried = HashSet<TxnId>()
        var page = open
        while (true) {
            val begun = page.filter { it.state == JournalState.BEGUN && it.txnId !in tried && !isResearch(it) }
                .take(config.maxPerPass)
            if (begun.isEmpty()) break
            for (record in begun) {
                tried += record.txnId
                when (val outcome = resolveOne(record)) {
                    // Its own transaction settled it while the pass waited for the lock.
                    null -> Unit
                    is TransactionOutcome.Committed -> committed += 1
                    is TransactionOutcome.Aborted -> aborted += 1
                    is TransactionOutcome.Failed -> failed += 1
                    is TransactionOutcome.Unresolved ->
                        left += OpenRecord(record.txnId, record.featureId, outcome.reason)
                    is TransactionOutcome.NotStarted ->
                        left += OpenRecord(record.txnId, record.featureId, outcome.reason)
                    TransactionOutcome.NoChange -> left += OpenRecord(record.txnId, record.featureId, "no change")
                }
            }
            // Only a full page can have more behind it.
            if (begun.size < config.maxPerPass) break
            page = try {
                journal.unresolved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("journal: the next open records cannot be read.", e)
                return ResolutionReport(committed, aborted, failed, reverted, left, readFailed = true, skipped = 0)
            }
        }
        reverted += settleRevertedRisky(left)
        return ResolutionReport(committed, aborted, failed, reverted, left, readFailed = false, skipped = 0)
    }

    /**
     * Marks `reverted` each risky change that is committed in the journal but whose value is back at
     * its previous value. A kill after a revert and before its journal write leaves the record
     * committed over the previous value.
     *
     * Only the newest record of each setting counts (an aborted record changed nothing, so it is
     * passed over), and only a forward change. A record whose value cannot be read is reported as
     * open, so the retries try it again. It only reads values and writes the journal: it never
     * writes a setting. Each record is checked under the lock of its setting and read again there,
     * so a revert that runs now is never marked in its place; while a call is active the record is
     * left for the pass after the call. Returns the count of records it marked.
     */
    private suspend fun settleRevertedRisky(left: MutableList<OpenRecord>): Int {
        val recent = try {
            journal.newestFirst(config.maxPerPass)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("journal: the recent records cannot be read. Committed risky changes are not checked.", e)
            return 0
        }
        val newestPerSetting = recent
            .filter { it.state != JournalState.ABORTED }
            .distinctBy { it.target }
        var marked = 0
        for (record in newestPerSetting) {
            if (record.state != JournalState.COMMITTED || !record.risky || record.revertOf != null) continue
            if (isResearch(record)) continue
            val action = byId[record.actionId]?.takeIf { it.featureId == record.featureId } ?: continue
            val target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)
            val result = targetLocks.withLock(action, target) { settleRiskyLocked(record, action, target) }
            when (result) {
                RiskyResult.MARKED -> marked += 1
                RiskyResult.KEPT -> Unit
                RiskyResult.CALL_ACTIVE ->
                    left += OpenRecord(record.txnId, record.featureId, CallContext.NO_CHANGE_DURING_CALL)
                RiskyResult.UNREADABLE ->
                    left += OpenRecord(record.txnId, record.featureId, "committed: the value cannot be read")
                RiskyResult.NOT_RECORDED ->
                    left += OpenRecord(record.txnId, record.featureId, "committed: the revert could not be recorded")
            }
        }
        return marked
    }

    private enum class RiskyResult { MARKED, KEPT, CALL_ACTIVE, UNREADABLE, NOT_RECORDED }

    /** One committed risky change of [settleRevertedRisky]. The caller holds the lock of its setting. */
    private suspend fun settleRiskyLocked(record: JournalRecord, action: ActionPlugin, target: Target): RiskyResult {
        if (calls.blocksChanges) return RiskyResult.CALL_ACTIVE
        // A revert that held the lock may have settled the record in the meantime.
        val fresh = try {
            journal.get(record.txnId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("journal: txn ${record.txnId.toText()} cannot be read again.", e)
            return RiskyResult.UNREADABLE
        }
        if (fresh == null || fresh.state != JournalState.COMMITTED) return RiskyResult.KEPT
        val actual = try {
            action.observe(target).takeIf { it.target == target && it.known }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("journal: the value of txn ${record.txnId.toText()} cannot be read.", e)
            null
        } ?: return RiskyResult.UNREADABLE
        val atPrevious = actual.holds(fresh.prevValue, absent = fresh.prevAbsent)
        val atNew = actual.holds(fresh.newValue, absent = fresh.newValue == null)
        if (!atPrevious || atNew) return RiskyResult.KEPT
        val persisted = try {
            journal.transition(fresh.txnId, JournalState.REVERTED, clock.wallMs(), readback = actual.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("journal: txn ${record.txnId.toText()} could not be marked reverted.", e)
            false
        }
        return if (persisted) RiskyResult.MARKED else RiskyResult.NOT_RECORDED
    }

    private fun isResearch(record: JournalRecord): Boolean = record.trigger == RestoreEverything.RESEARCH_TRIGGER

    private fun ActualState.holds(value: String?, absent: Boolean): Boolean =
        known && if (absent) this.absent else !this.absent && this.value == value

    /**
     * Settles one open record under the lock of its setting, from the record as it is read again
     * under that lock. Null when its own transaction settled it while the pass waited for the lock.
     */
    private suspend fun resolveOne(record: JournalRecord): TransactionOutcome? {
        val action = byId[record.actionId]
        if (action == null || action.featureId != record.featureId) {
            log.warn("journal: txn ${record.txnId.toText()} has no bound action. It stays open.")
            return TransactionOutcome.NotStarted(NO_ACTION)
        }
        val target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)
        return try {
            targetLocks.withLock(action, target) {
                if (calls.blocksChanges) return@withLock TransactionOutcome.NotStarted(CallContext.NO_CHANGE_DURING_CALL)
                val fresh = journal.get(record.txnId)
                when {
                    fresh == null || fresh.state != JournalState.BEGUN -> null
                    fresh.revertOf != null -> reverter.resolveOpenRevert(fresh, action)
                    else -> runtime.resolveHoldingLock(fresh, action)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("journal: txn ${record.txnId.toText()} could not be resolved.", e)
            TransactionOutcome.Unresolved(record.txnId, "error: ${e::class.java.simpleName}")
        }
    }

    companion object {
        /** The reason of a record whose action is not bound in this app. */
        const val NO_ACTION: String = "no_action"
    }

    /** The system clocks, for the constructors without the platform clock. */
    private object WallClock : Clock {
        override fun elapsedNs(): Long = System.nanoTime()

        override fun wallMs(): Long = System.currentTimeMillis()
    }
}

/**
 * The limits of the start-up resolution.
 *
 * @property maxPerPass the most open records that one pass resolves.
 */
data class ResolverConfig(val maxPerPass: Int) {
    init {
        require(maxPerPass in 1..MAX_PER_PASS) { "One pass resolves from 1 to $MAX_PER_PASS records." }
    }

    companion object {
        private const val MAX_PER_PASS: Int = 1_024

        /** The limits that the app uses: 256 records per pass. */
        val DEFAULT: ResolverConfig = ResolverConfig(maxPerPass = 256)
    }
}

/** A record that a pass left open, and why. */
data class OpenRecord(val txn: TxnId, val featureId: String, val reason: String)

/**
 * The result of one pass.
 *
 * @property readFailed true when the journal could not be read. Nothing was resolved then.
 * @property skipped open records that the pass did not try. A pass tries every page, so this is 0.
 */
data class ResolutionReport(
    val committed: Int,
    val aborted: Int,
    val failed: Int,
    val reverted: Int,
    val open: List<OpenRecord>,
    val readFailed: Boolean,
    val skipped: Int,
) {
    /** True when the journal was read and no record stays open. */
    val complete: Boolean
        get() = !readFailed && open.isEmpty() && skipped == 0

    companion object {
        /** The report of a pass that could not read the journal. */
        fun readFailed(): ResolutionReport = ResolutionReport(0, 0, 0, 0, emptyList(), readFailed = true, skipped = 0)
    }
}

/** Where the start-up resolution is. */
sealed interface ResolutionState {
    /** [JournalStartupResolver.start] was not called yet. */
    data object NotStarted : ResolutionState

    /** A pass runs. */
    data object Running : ResolutionState

    /** A pass left records open; the next pass starts when [JournalStartupResolver.retry] is called or a trigger emits. */
    data class Waiting(val last: ResolutionReport) : ResolutionState

    /** The last pass left no record open. A later retry or trigger makes one more pass. */
    data class Done(val last: ResolutionReport) : ResolutionState
}
