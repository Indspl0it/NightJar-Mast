package dev.nightjar.mast.enforcement.readmodel

import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.store.JournalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.runningFold
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * [JournalReadModel] on the enforcement journal.
 *
 * - The live changes, the change log and the Timeline changes fold the newest
 *   [ReadLimits.MAX_ITEMS] journal records and the [JournalContext] (see [JournalFold]). They
 *   run again at each journal change and at each new context. No timer runs.
 * - The allowed-radio matrix reads the phone through [RadioReadback] at the first collect, at each
 *   journal change and at each event of [RadioReadback.changes]. A read that has started always
 *   completes: events that arrive meanwhile merge into one more read. A SIM that cannot be read
 *   shows unknown fields, never a fault. The avoided cell count is the number of applied live
 *   changes of the features in [avoidFeatureIds] (one for each SIM).
 * - Every fold runs on [readContext], never on the collector's thread. The class keeps no state and
 *   takes no lock, so any number of collectors can run at once.
 * - A failed journal read logs one line without identifiers and emits nothing that round, so a
 *   failure never reads as "nothing changed".
 *
 * The log covers the newest [ReadLimits.MAX_ITEMS] records. A Timeline span that starts before the
 * oldest of them shows only the changes that the journal still holds.
 */
class StoreJournalReadModel(
    private val journal: JournalStore,
    private val context: JournalContextSource,
    private val radio: RadioReadback,
    private val clock: () -> Long,
    private val avoidFeatureIds: Set<String> = emptySet(),
    private val readContext: CoroutineContext = EmptyCoroutineContext,
    private val journalChanges: Flow<Unit>? = null,
) : JournalReadModel {

    /**
     * The newest journal records. With [journalChanges] (one item at the start, one at each change of
     * the journal tables) a read that fails logs one line and the flow goes on: the next change reads
     * again, so no retry and no timer runs. A read that has started completes; changes that arrive
     * meanwhile merge into one more read. Without it the flow is the store's own flow, which ends at a
     * failure.
     */
    private fun records(): Flow<List<JournalRecord>> {
        val changes = journalChanges ?: return journal.observe(ReadLimits.MAX_ITEMS).catch { failed(it) }
        return changes.conflate().mapNotNull {
            try {
                journal.newestFirst(ReadLimits.MAX_ITEMS, null)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                failed(e)
                null
            }
        }
    }

    /** The journal and the context together, one pair at each change of either. */
    private fun inputs() = combine(
        records(),
        context.context().catch { failed(it) },
    ) { records, ctx -> records to ctx }

    override fun appliedNow(): Flow<List<AppliedRow>> =
        inputs().map { (records, ctx) -> JournalFold.liveRows(records, ctx) }
            .distinctUntilChanged()
            .flowOn(readContext)

    override fun allowedNow(): Flow<AllowedNow> =
        combine(
            records(),
            context.context().catch { failed(it) },
            // The first value is the start; each radio event counts one more, so the matrix reads again.
            radio.changes.catch { failed(it) }.runningFold(0L) { count, _ -> count + 1L },
        ) { records, ctx, _ -> avoidedCells(records, ctx) }
            .conflate()
            .map { avoided -> readMatrix(avoided) }
            .distinctUntilChanged()
            .flowOn(readContext)

    /** One cell avoidance is live for each SIM whose avoid-cell feature is applied and not paused or held. */
    private fun avoidedCells(records: List<JournalRecord>, ctx: JournalContext): Int =
        if (avoidFeatureIds.isEmpty()) {
            0
        } else {
            JournalFold.liveRows(records.filter { it.featureId in avoidFeatureIds }, ctx)
                .count { it.state == AppliedState.APPLIED }
        }

    override fun changeLog(limit: Int): Flow<ChangeLog> {
        val count = ReadLimits.items(limit)
        return inputs().map { (records, ctx) ->
            ChangeLog(
                entries = JournalFold.entries(records, ctx).take(count),
                revertibleCount = JournalFold.revertibleCount(JournalFold.liveRows(records, ctx)),
            )
        }.distinctUntilChanged().flowOn(readContext)
    }

    override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> =
        inputs().map { (records, ctx) ->
            JournalFold.entries(records, ctx).filter { it.atMs in span }.reversed().take(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged().flowOn(readContext)

    override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> {
        require(featureId.isNotBlank()) { "A feature needs an ID." }
        val count = ReadLimits.items(limit)
        return inputs().map { (records, ctx) ->
            JournalFold.entries(records.filter { it.featureId == featureId }, ctx).take(count)
        }.distinctUntilChanged().flowOn(readContext)
    }

    /** Reads every SIM and builds the matrix. Never throws, except for a cancellation. */
    private suspend fun readMatrix(avoided: Int): AllowedNow {
        val sims = guarded(emptyList()) { radio.sims() }.filter { !it.isDevice }.distinct().sortedBy { it.index }
        val rows = sims.map { sim -> rowOf(guarded(SimReadback(sim)) { radio.read(sim) }.copy(sim = sim)) }
        return AllowedNow(rows = rows, avoidedCells = avoided.coerceAtLeast(0), checkedMs = clock().coerceAtLeast(0L))
    }

    private fun rowOf(read: SimReadback): AllowedRow {
        val known = read.generations
        val states = RadioGeneration.entries.associateWith { generation ->
            when {
                known == null || generation in read.unknownGenerations -> AllowState.UNKNOWN
                generation in known -> AllowState.ALLOWED
                else -> AllowState.BLOCKED
            }
        }
        return AllowedRow(
            sim = read.sim,
            generations = states,
            requireEncryption = read.requireEncryption,
            wifiCalling = read.wifiCalling,
        )
    }

    private suspend fun <T> guarded(fallback: T, read: suspend () -> T): T = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "A radio read-back failed (${e.javaClass.simpleName}); the value shows as unknown.")
        fallback
    }

    private fun failed(e: Throwable) {
        if (e is CancellationException) throw e
        NjLog.w(TAG, "A journal read failed (${e.javaClass.simpleName}); the last result stays.")
    }

    private companion object {
        const val TAG: String = "JournalReadModel"
    }
}
