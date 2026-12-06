package dev.nightjar.mast.baseline.store

import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.BinCalendar
import dev.nightjar.mast.baseline.stats.BinRef
import dev.nightjar.mast.baseline.stats.RestoreResult
import dev.nightjar.mast.baseline.stats.SavedBin
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Settings of the baseline store.
 *
 * @property retentionMs The saved bins of a SIM that is not in the phone are deleted when their
 *   latest save is this old. The default is 28 days.
 * @property purgeIntervalMs The shortest time between two retention checks during saves.
 * @property maxHeldSamples The most samples held aside during open incidents.
 * @property maxOpenIncidents The most incidents open at the same time.
 * @property maxPendingBins The most changed bins that wait for a save that worked.
 * @property saveAfterChanges The saver writes after this many changes (samples, imports, closed
 *   incidents). Fewer changes wait for the next batch or for the save when the app stops.
 * @property maxExportEntries The most bins in one export, and the most that an import reads.
 */
data class BaselineStoreConfig(
    val retentionMs: Long = DEFAULT_RETENTION_MS,
    val purgeIntervalMs: Long = BinCalendar.DAY_MS,
    val maxHeldSamples: Int = DEFAULT_MAX_HELD_SAMPLES,
    val maxOpenIncidents: Int = DEFAULT_MAX_OPEN_INCIDENTS,
    val maxPendingBins: Int = DEFAULT_MAX_PENDING_BINS,
    val saveAfterChanges: Int = DEFAULT_SAVE_AFTER_CHANGES,
    val maxExportEntries: Int = DEFAULT_MAX_EXPORT_ENTRIES,
) {
    init {
        require(retentionMs in BinCalendar.DAY_MS..MAX_RETENTION_MS) {
            "retentionMs must be one day to one year: $retentionMs"
        }
        require(purgeIntervalMs in BinCalendar.MINUTE_MS..BinCalendar.WEEK_MS) {
            "purgeIntervalMs must be one minute to one week: $purgeIntervalMs"
        }
        require(maxHeldSamples in 1..MAX_LIMIT) { "maxHeldSamples must be 1 to $MAX_LIMIT: $maxHeldSamples" }
        require(maxOpenIncidents in 1..MAX_LIMIT) { "maxOpenIncidents must be 1 to $MAX_LIMIT: $maxOpenIncidents" }
        require(maxPendingBins in 1..MAX_LIMIT) { "maxPendingBins must be 1 to $MAX_LIMIT: $maxPendingBins" }
        require(saveAfterChanges in 1..MAX_LIMIT) { "saveAfterChanges must be 1 to $MAX_LIMIT: $saveAfterChanges" }
        require(maxExportEntries in 1..MAX_LIMIT) { "maxExportEntries must be 1 to $MAX_LIMIT: $maxExportEntries" }
    }

    companion object {
        const val DEFAULT_RETENTION_MS: Long = 28 * BinCalendar.DAY_MS
        const val DEFAULT_MAX_HELD_SAMPLES: Int = 8_192
        const val DEFAULT_MAX_OPEN_INCIDENTS: Int = 256
        const val DEFAULT_MAX_PENDING_BINS: Int = 65_536
        const val DEFAULT_SAVE_AFTER_CHANGES: Int = 32
        const val DEFAULT_MAX_EXPORT_ENTRIES: Int = 65_536
        const val MAX_LIMIT: Int = 1_048_576
        private const val MAX_RETENTION_MS: Long = 366 * BinCalendar.DAY_MS
    }
}

/**
 * The learning state of one key.
 *
 * @property learning True while the key holds fewer days of data than the learning period, or
 *   when the clock is not known. Answers of a learning key are marked, so the correlator caps them.
 * @property days The distinct days of data that the key holds in the kept weeks.
 */
data class LearningInfo(val learning: Boolean, val days: Int)

/**
 * The bins that a restore read, by result.
 *
 * @property restored Bins merged into memory.
 * @property alreadyRestored Bins that were restored before in this process. Nothing changed.
 * @property rejected Bins that the statistics refused: bad data, a bad checksum or a bad bin number.
 * @property invalidRows Rows with a key field that is not valid (network, metric, SIM hash or area).
 * @property deferred Bins not restored because memory was full of keys restored in the same pass.
 *   The least recently saved keys are deferred. They stay saved and merge when their key comes back.
 */
data class RestoreTally(
    val restored: Int,
    val alreadyRestored: Int,
    val rejected: Int,
    val invalidRows: Int,
    val deferred: Int = 0,
)

/**
 * The result of a retention check.
 *
 * @property simsDeleted SIMs whose saved bins were deleted.
 * @property rowsDeleted Saved bins deleted.
 * @property clockUnknown True when the clock was not plausible. Then nothing is deleted.
 * @property failed True when the store refused a read or a delete. The next check tries again.
 */
data class PurgeResult(val simsDeleted: Int, val rowsDeleted: Int, val clockUnknown: Boolean, val failed: Boolean)

/** The result of a start. [simsNotLoaded] SIMs could not be read and are tried again at each save. */
data class StartResult(val tally: RestoreTally, val simsNotLoaded: Int, val purge: PurgeResult)

/** The result of a save. Each case gives the number of changed bins that still wait. */
sealed interface SaveResult {
    val pending: Int

    /** [rows] bins were written. */
    data class Saved(val rows: Int, override val pending: Int) : SaveResult

    /** No bin was ready to write. Bins of a SIM that is not read yet, or not reset yet, wait. */
    data class NothingToSave(override val pending: Int) : SaveResult

    /** The store refused the write. Every bin waits for the next save. */
    data class Failed(override val pending: Int) : SaveResult

    /** The clock was not plausible, so no save time is known. Nothing was written. */
    data class ClockUnknown(override val pending: Int) : SaveResult
}

/**
 * The result of a SIM change.
 *
 * @property save The save of every changed bin before the change.
 * @property simsRetired SIMs that left the phone. Their keys left memory and their saved bins stay.
 * @property keysRetired Keys that left memory.
 * @property heldDiscarded Held samples of the SIMs that left.
 * @property restore The bins read for the SIMs that came in.
 * @property simsNotLoaded SIMs that came in but could not be read.
 * @property purge The retention check after the change.
 */
data class SimChangeResult(
    val save: SaveResult,
    val simsRetired: Int,
    val keysRetired: Int,
    val heldDiscarded: Int,
    val restore: RestoreTally,
    val simsNotLoaded: Int,
    val purge: PurgeResult,
)

/** The result of a reset of one SIM. */
sealed interface ResetResult {
    /** Memory and the store hold nothing of the SIM now. */
    data class Done(val keysRemoved: Int, val rowsDeleted: Int, val heldDiscarded: Int) : ResetResult

    /**
     * Memory holds nothing of the SIM, but the store refused the delete. Each save tries the delete
     * again, and writes no bin of the SIM until it works. A process kill before that brings the
     * old bins back at the next start.
     */
    data class DeleteFailed(val keysRemoved: Int, val heldDiscarded: Int) : ResetResult
}

/**
 * The result of an export.
 *
 * @property entries Bins in the export.
 * @property skippedClusterKeys Keys of one tower cluster that were left out, because a cluster key
 *   names cells.
 * @property truncatedBins Bins left out because the export was full.
 * @property simsNotRestored Current SIMs whose saved bins could not be read, so the export holds
 *   only what they learned since the start.
 */
class ExportResult(
    data: ByteArray,
    val entries: Int,
    val skippedClusterKeys: Int,
    val truncatedBins: Int,
    val simsNotRestored: Int,
) {
    private val bytes = data.copyOf()

    /** A copy of the export data. */
    val data: ByteArray get() = bytes.copyOf()

    override fun toString(): String =
        "ExportResult(bytes=${bytes.size}, entries=$entries, skippedClusterKeys=$skippedClusterKeys, " +
            "truncatedBins=$truncatedBins, simsNotRestored=$simsNotRestored)"
}

/** The result of an import. */
sealed interface ImportResult {
    /**
     * The data was valid. [restore] tells what each bin did, and [save] how the bins were written.
     * [simsSkipped] counts SIMs not in the phone whose saved bins could not be read. Their bins were
     * not imported, so the import never replaces a saved history that it could not see.
     */
    data class Imported(val restore: RestoreTally, val save: SaveResult, val simsSkipped: Int) : ImportResult

    /** The data was not valid. Nothing changed. */
    data class Rejected(val reason: ImportRejectReason) : ImportResult
}

/**
 * The counters of the store.
 *
 * @property invalidRows Saved rows with a key field that is not valid.
 * @property loadFailures Reads of the saved bins of a SIM that the store refused.
 * @property saveFailures Writes that the store refused.
 * @property deleteFailures Reset deletes that the store refused.
 * @property purgeFailures Retention reads or deletes that the store refused.
 * @property pendingDropped Changed bins that were removed before a save worked: the queue was full,
 *   or their SIM left before its saved bins could be read.
 * @property rowsPurged Saved bins deleted by the retention check.
 * @property pendingBins Changed bins that wait for a save now.
 * @property gate The counters of the samples held during incidents.
 * @property heldSaveFailures Writes of the held samples that the store refused.
 * @property binsHeldForHeldDelete Changed bins that a save left waiting because the held row of a
 *   sample folded into them was not deleted yet. A bin counts once for each save that waited for it.
 */
data class StoreCounters(
    val invalidRows: Long,
    val loadFailures: Long,
    val saveFailures: Long,
    val deleteFailures: Long,
    val purgeFailures: Long,
    val pendingDropped: Long,
    val rowsPurged: Long,
    val pendingBins: Int,
    val gate: GateCounters,
    val heldSaveFailures: Long = 0L,
    val binsHeldForHeldDelete: Long = 0L,
)

/**
 * Keeps the baselines across restarts, holds samples aside during incidents, starts fresh keys for
 * a new SIM, deletes old keys after the retention time, and exports and imports baselines.
 *
 * Samples go in through [addCount], [addTrials] and [addExposure]. Queries go to [stats].
 *
 * Durability:
 * - [save] writes every changed bin, one row per bin (bin -1 for a bin that covers the full week),
 *   in one store transaction. A process kill or a power loss loses only the samples since the last
 *   save that worked. [runSaver] saves after a batch of changes (see
 *   [BaselineStoreConfig.saveAfterChanges]) and saves nothing while nothing changes. The caller
 *   also saves before the process stops, so a batch that is not full is not lost.
 * - A write that fails keeps the changed bins in memory and the next save writes them again. A
 *   newer change of the same bin replaces the waiting one.
 * - [start] restores every saved bin of the current SIMs. Each bin carries a checksum: a damaged
 *   or cut row is refused and counted, never trusted.
 * - When the saved bins of a SIM cannot be read, no bin of that SIM is written until a read works.
 *   So a partial memory state never replaces a saved history.
 * - Before [start], and for a SIM that is not announced by [start] or [simsChanged], no learned bin
 *   is written. Its samples wait until the SIM is announced and its saved bins are merged in.
 * - Held samples are saved too, when a [HeldSamplePersistence] is given: a held sample asks for a
 *   save at once, so a process kill loses none of them. A save that fails leaves the changes on the
 *   list and the next save writes them again. [start] puts the saved samples back with the
 *   incidents they wait for, and [incidentsReconciled] discards the samples of an incident that
 *   closed while the app did not run. The held rows are written before the bins, so a sample that
 *   folded is not held again after a kill. If the held write fails, the bins of a key that holds
 *   a folded sample whose row is not deleted wait for the next save, so a kill never folds that
 *   sample twice. The bins of every other key are still written, so a broken held table never
 *   blocks learning. The other order of failure (the delete works and the bin write fails) loses
 *   the sample on a kill, which is the safe direction.
 * - Open incidents and a reset that is not deleted yet live in memory only.
 * - Memory holds at most [dev.nightjar.mast.baseline.stats.BaselineConfig.maxKeys] keys. A key that
 *   comes back after an eviction, or that a start deferred, merges its saved rows before any of
 *   its bins is written, so travel past the key cap never replaces saved weeks.
 * - A bin of a SIM that has no SIM row yet waits; the other bins of the same save are written.
 *
 * Every function that touches the store runs under one lock, so a save never writes a bin that a
 * reset removed. This class is safe to call from many threads and coroutines.
 *
 * @param stats The statistics that this store fills and restores.
 * @param persistence Where the bins are saved.
 * @param nowMs The clock, in UTC epoch milliseconds. It gives the save time of each row.
 * @param config The settings.
 * @param heldPersistence Where the held samples are saved, or null to keep them in memory only.
 */
class BaselineStore(
    private val stats: BaselineStats,
    private val persistence: BaselinePersistence,
    private val nowMs: () -> Long,
    private val config: BaselineStoreConfig = BaselineStoreConfig(),
    private val heldPersistence: HeldSamplePersistence? = null,
) {
    /**
     * A changed bin that waits for a save. [approved] is true when the bin may be written whatever
     * the SIM state is now: its SIM was current and read when the bin was taken, or it came from an
     * import or from a merge with the saved rows.
     */
    private class Pending(val saved: SavedBin, val info: LearningInfo, val approved: Boolean)

    private class Tally {
        var restored = 0
        var alreadyRestored = 0
        var rejected = 0
        var invalidRows = 0
        var deferred = 0

        fun add(result: RestoreResult) {
            when (result) {
                RestoreResult.RESTORED -> restored++
                RestoreResult.ALREADY_RESTORED -> alreadyRestored++
                RestoreResult.REJECTED -> rejected++
                RestoreResult.DEFERRED -> deferred++
            }
        }

        fun result(): RestoreTally = RestoreTally(restored, alreadyRestored, rejected, invalidRows, deferred)
    }

    private val mutex = Mutex()

    /** Holds one mark that a bin changed since the last wait of [runSaver]. */
    private val changed = Channel<Unit>(Channel.CONFLATED)

    /** How many changes came since the last batch that [runSaver] took. */
    private val changesSinceBatch = AtomicInteger(0)
    private val gate = OutlierGate(stats, config.maxHeldSamples, config.maxOpenIncidents)

    // Guarded by mutex.
    private var current: Set<String> = emptySet()
    private val unrestored = HashSet<String>()
    private val resetPending = HashSet<String>()
    private val pending = LinkedHashMap<Pair<BaselineKey, Int>, Pending>()
    private var lastPurgeMs: Long? = null

    private val invalidRows = AtomicLong()
    private val loadFailures = AtomicLong()
    private val saveFailures = AtomicLong()
    private val deleteFailures = AtomicLong()
    private val purgeFailures = AtomicLong()
    private val pendingDropped = AtomicLong()
    private val rowsPurged = AtomicLong()
    private val heldSaveFailures = AtomicLong()
    private val binsHeldForHeldDelete = AtomicLong()

    @Volatile
    private var pendingCount = 0

    // Guarded by mutex. Before the start no SIM is known, so no learned bin is written.
    private var started = false

    // Guarded by mutex. True when the saved held rows were read, so held rows may be written.
    private var heldReady = false

    /**
     * Restores the saved bins of [currentSims] (ICCID hashes) and runs the retention check. Samples
     * that came in before the start merge with the restored bins. A second start restores nothing
     * twice.
     */
    suspend fun start(currentSims: Set<String>): StartResult = mutex.withLock {
        current = currentSims.toSet()
        started = true
        val tally = Tally()
        var notLoaded = 0
        // One pass for all SIMs, so a later SIM never evicts the keys an earlier SIM just restored.
        val protect = HashSet<BaselineKey>()
        for (hash in current) {
            if (!restoreSim(hash, tally, protect)) notLoaded++
        }
        restoreHeldLocked()
        val purge = purgeLocked(plausibleNow())
        updatePendingCount()
        StartResult(tally.result(), notLoaded, purge)
    }

    /** Writes every changed bin to the store. */
    suspend fun save(): SaveResult = mutex.withLock { saveLocked() }

    /**
     * Saves after a batch of changes, until the caller cancels it. There is no timer: the mark of a
     * change wakes the saver, and it saves when [BaselineStoreConfig.saveAfterChanges] changes have
     * come since the last batch. Many samples go into one save. While nothing changes, nothing
     * runs. The caller also saves before the process stops, for the changes of a batch that is not
     * full.
     *
     * A sample that made a key (new, or back after an eviction) also wakes it: the saver then
     * merges the saved rows of that key's changed bins at once, so queries see the saved weeks
     * again before the batch is full.
     */
    suspend fun runSaver(): Nothing {
        while (true) {
            changed.receive()
            if (changesSinceBatch.get() < config.saveAfterChanges) {
                if (stats.freshKeys() > 0) mutex.withLock { if (started) mergeLocked() }
                continue
            }
            changesSinceBatch.set(0)
            save()
        }
    }

    private fun marked(weight: Int = 1) {
        changesSinceBatch.addAndGet(weight)
        changed.trySend(Unit)
    }

    /**
     * The weight of a sample. A held sample asks for a save at once, because only a save keeps it
     * through a process kill. Samples that come while a save runs share the next save.
     */
    private fun weightOf(result: RecordResult): Int =
        if (result is RecordResult.Held && heldPersistence != null) config.saveAfterChanges else 1

    /** Adds [amount] events or units of a count or amount metric at [atMs]. */
    fun addCount(key: BaselineKey, atMs: Long, amount: Long = 1L): RecordResult =
        gate.addCount(key, atMs, amount).also { marked(weightOf(it)) }

    /** Adds [successes] out of [trials] of a ratio metric at [atMs]. */
    fun addTrials(key: BaselineKey, atMs: Long, successes: Long, trials: Long): RecordResult =
        gate.addTrials(key, atMs, successes, trials).also { marked(weightOf(it)) }

    /** Adds observed time from [fromMs] (inclusive) to [toMs] (exclusive) of a count or amount metric. */
    fun addExposure(key: BaselineKey, fromMs: Long, toMs: Long): RecordResult =
        gate.addExposure(key, fromMs, toMs).also { marked(weightOf(it)) }

    /** Notes that the incident [id] is open on the SIM [iccidHash]. Its samples are held from now on. */
    fun incidentOpened(iccidHash: String, id: IncidentId): OpenResult = gate.incidentOpened(iccidHash, id)

    /**
     * Notes that the incident [id] on the SIM [iccidHash] closed with [verdict]. Held samples fold in
     * only when [verdict] is [Verdict.INFO]. A null (unknown) verdict discards them.
     */
    fun incidentClosed(iccidHash: String, id: IncidentId, verdict: Verdict?): CloseResult =
        gate.incidentClosed(iccidHash, id, verdict).also { marked(weightOfClose(it)) }

    /**
     * Closes every incident that the start brought back from the saved held samples and that no
     * [incidentOpened] call confirmed, with an unknown verdict. The samples that wait for them are
     * discarded. Call it once the open incidents are known after a start. Returns the number of
     * incidents that it closed.
     */
    fun incidentsReconciled(): Int {
        val closed = gate.reconcileRestored()
        if (closed > 0) marked(if (heldPersistence != null) config.saveAfterChanges else 1)
        return closed
    }

    // A close that moved held samples changes the saved rows, so it asks for a save at once.
    private fun weightOfClose(result: CloseResult): Int {
        val moved = result is CloseResult.Closed && (result.folded > 0 || result.discarded > 0)
        return if (moved && heldPersistence != null) config.saveAfterChanges else 1
    }

    /** Returns the learning state of [key]. A key with no data is learning with 0 days. */
    fun learning(key: BaselineKey): LearningInfo = learningOf(key)

    /**
     * Applies a change of the SIMs in the phone. It saves first. A SIM that left takes its keys out
     * of memory, and its saved bins stay until the retention check deletes them. A SIM that came in
     * restores its saved bins, or starts fresh keys when it has none.
     */
    suspend fun simsChanged(currentSims: Set<String>): SimChangeResult = mutex.withLock {
        val next = currentSims.toSet()
        val gone = current - next
        val added = next - current
        val save = saveLocked()
        var keysRetired = 0
        var heldDiscarded = 0
        for (hash in gone) {
            heldDiscarded += gate.dropSim(hash)
            if (unrestored.remove(hash)) {
                // Never write a partial state over the saved history of a SIM that was not read. An
                // approved waiting bin (an import that read the saved bins first) stays.
                pendingDropped.addAndGet(removePendingOf(hash, approvedToo = false).toLong())
            }
            keysRetired += stats.removeKeys { it.isForSim(hash) }
        }
        current = next
        val tally = Tally()
        var notLoaded = 0
        val protect = HashSet<BaselineKey>()
        for (hash in added) {
            if (!restoreSim(hash, tally, protect)) notLoaded++
        }
        val purge = purgeLocked(plausibleNow())
        // The held rows of the SIMs that left are deleted with them.
        if (started) saveHeldLocked()
        updatePendingCount()
        SimChangeResult(save, gone.size, keysRetired, heldDiscarded, tally.result(), notLoaded, purge)
    }

    /**
     * Forgets everything learned for the SIM [iccidHash]: keys in memory, held samples, waiting bins
     * and saved bins. Queries then answer as learning with no data.
     */
    suspend fun reset(iccidHash: String): ResetResult = mutex.withLock {
        val keysRemoved = stats.removeKeys { it.isForSim(iccidHash) }
        val heldDiscarded = gate.dropSim(iccidHash)
        removePendingOf(iccidHash)
        unrestored.remove(iccidHash)
        resetPending.add(iccidHash)
        val deleted = retryDelete(iccidHash)
        // The held rows of the SIM go with its other data.
        if (started) saveHeldLocked()
        updatePendingCount()
        if (deleted != null) {
            ResetResult.Done(keysRemoved, deleted, heldDiscarded)
        } else {
            ResetResult.DeleteFailed(keysRemoved, heldDiscarded)
        }
    }

    /**
     * Exports the baselines of the current SIMs for the profile export. The export holds the SIM
     * hash, never the card identifier, and no cluster key.
     */
    suspend fun export(): ExportResult = mutex.withLock {
        retryLocked()
        updatePendingCount()
        val keys = stats.keys().filter { it.iccidHash in current && it.iccidHash !in resetPending }
        val (clusterKeys, operatorKeys) = keys.partition { it.clusterKey != null }
        // A key goes into the export with all its bins or not at all, so an import never gets a
        // key with only some of its weekday and hour bins.
        val kept = ArrayList<SavedBin>()
        var truncated = 0
        for (key in operatorKeys) {
            val bins = stats.savedBins(key)
            if (kept.size + bins.size <= config.maxExportEntries) kept.addAll(bins) else truncated += bins.size
        }
        ExportResult(
            data = BaselineExportCodec.encode(kept),
            entries = kept.size,
            skippedClusterKeys = clusterKeys.size,
            truncatedBins = truncated,
            simsNotRestored = current.count { it in unrestored },
        )
    }

    /**
     * Validates [data] from a profile export and restores its bins. Invalid data changes nothing.
     *
     * - A bin that this store restored already wins: the imported bin reads as already restored and
     *   changes nothing. So an import never replaces a saved history.
     * - For each imported bin that memory does not hold checked (a SIM that is not in the phone, a
     *   key that was deferred or evicted), the saved row is read first, so that rule holds for it
     *   too. The bins of a SIM whose saved rows cannot be read, or whose reset is not deleted yet,
     *   are skipped ([ImportResult.Imported.simsSkipped]).
     * - Before [start], every SIM counts as not in the phone, and the restored bins wait for the
     *   first save after the start.
     * - The restored bins are saved. Bins of a SIM that is not in the phone then leave memory and
     *   stay saved only. They restore when that SIM comes in within the retention time.
     */
    suspend fun import(data: ByteArray): ImportResult {
        val bins = when (val decoded = BaselineExportCodec.decode(data, config.maxExportEntries)) {
            is BaselineExportCodec.Decoded.Rejected -> return ImportResult.Rejected(decoded.reason)
            is BaselineExportCodec.Decoded.Ok -> decoded.bins
        }
        return mutex.withLock {
            retryLocked()
            val keysBefore = stats.keys().toSet()
            val sims = bins.mapTo(LinkedHashSet()) { it.key.iccidHash }
            val absent = sims.filter { it !in current }.toSet()
            // A current SIM still not read after the retry, or a SIM whose reset is not deleted
            // yet, has a saved history this import cannot see. Its bins are skipped.
            val skipped = sims.filterTo(HashSet()) { hash ->
                if (hash in absent) hash in resetPending && retryDelete(hash) == null else hash in unrestored || hash in resetPending
            }
            // Read the saved row of every imported bin that memory does not hold checked: keys that
            // are not held (an absent SIM, a deferred or evicted key) and bins never checked. A
            // SIM whose read fails is skipped, so the import never replaces a history it could
            // not see.
            val savedRows = HashMap<BaselineKey, MutableList<SavedBin>>()
            val toRead = bins.asSequence()
                .filter { it.key.iccidHash !in skipped }
                .map { BinRef(it.key, it.bin) }
                .filter { !stats.isChecked(it) }
                .distinct()
                .groupBy { it.key.iccidHash }
            val readRefs = HashMap<BaselineKey, MutableList<BinRef>>()
            for ((hash, refs) in toRead) {
                val rows = readBins(hash, refs)
                if (rows == null) {
                    skipped.add(hash)
                    continue
                }
                rows.forEach { savedRows.getOrPut(it.key) { ArrayList() }.add(it) }
                refs.forEach { readRefs.getOrPut(it.key) { ArrayList() }.add(it) }
            }
            val tally = Tally()
            // Key by key: merge the saved rows, then the imported bins, then queue a copy of the
            // merged key. A later eviction then loses nothing.
            val byKey = LinkedHashMap<BaselineKey, MutableList<SavedBin>>()
            bins.forEach { if (it.key.iccidHash !in skipped) byKey.getOrPut(it.key) { ArrayList() }.add(it) }
            for ((key, keyBins) in byKey) {
                savedRows[key]?.forEach { stats.restore(it, fromStore = true) }
                var touched = false
                for (saved in keyBins) {
                    val result = stats.restore(saved)
                    tally.add(result)
                    if (result == RestoreResult.RESTORED) touched = true
                }
                // Checked only now: the key exists in memory, and its saved rows are merged.
                readRefs[key]?.forEach { stats.markChecked(it) }
                if (touched) {
                    val info = learningOf(key)
                    stats.savedBins(key).forEach { putPending(it, info, approved = true) }
                }
            }
            val save = saveLocked()
            // The waiting bins are copies, so a key can leave memory before its save works. Keys
            // that were in memory before the import stay; they now hold the merged saved bins.
            stats.removeKeys { it.iccidHash in absent && it !in keysBefore }
            updatePendingCount()
            ImportResult.Imported(tally.result(), save, skipped.size)
        }
    }

    /** Returns the counters. */
    fun counters(): StoreCounters = StoreCounters(
        invalidRows = invalidRows.get(),
        loadFailures = loadFailures.get(),
        saveFailures = saveFailures.get(),
        deleteFailures = deleteFailures.get(),
        purgeFailures = purgeFailures.get(),
        pendingDropped = pendingDropped.get(),
        rowsPurged = rowsPurged.get(),
        pendingBins = pendingCount,
        gate = gate.counters(),
        heldSaveFailures = heldSaveFailures.get(),
        binsHeldForHeldDelete = binsHeldForHeldDelete.get(),
    )

    // Everything below runs with the mutex held.

    private suspend fun saveLocked(): SaveResult {
        // Before the start no SIM is known or read, so nothing may be written. The changed bins
        // stay marked in the statistics and merge with the saved bins at the start.
        if (!started) return SaveResult.NothingToSave(pending.size)
        // The held rows go first, so a sample that folded is gone from the saved rows before its
        // bin is written. A failure here holds back only the bins that a folded sample changed.
        saveHeldLocked()
        return saveBinsLocked()
    }

    /** Writes the changes of the held samples. A failed write leaves them on the list. */
    private suspend fun saveHeldLocked() {
        val target = heldPersistence ?: return
        // Nothing is written until the saved rows were read: a new row could replace a saved row
        // that was never read. The next save tries the read again.
        if (!heldReady) restoreHeldLocked()
        if (!heldReady) return
        val changes = gate.pendingChanges()
        if (changes.isEmpty) return
        try {
            target.apply(changes.deleteIds, changes.upserts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            heldSaveFailures.incrementAndGet()
            return
        }
        gate.acknowledge(changes)
    }

    /**
     * Puts the saved held samples back, for the SIMs that are in the phone. Rows of other SIMs and
     * rows that are not valid are deleted. A read that fails is counted and leaves the gate empty:
     * the saved rows stay, and the next start reads them again.
     */
    private suspend fun restoreHeldLocked() {
        val source = heldPersistence ?: return
        val rows = try {
            source.loadAll()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadFailures.incrementAndGet()
            return
        }
        val result = gate.restore(rows, current)
        heldReady = true
        if (result.restored + result.discarded + result.dropped > 0) marked(config.saveAfterChanges)
    }

    private suspend fun saveBinsLocked(): SaveResult {
        val now = plausibleNow() ?: return SaveResult.ClockUnknown(pending.size)
        retryLocked()
        // Keys made since the last save (new, or back after an eviction) take their saved rows
        // first. A bin whose read fails stays unchecked, so takeDirty leaves it for a later save.
        mergeLocked()
        // Unchecked bins of a SIM that is not read or not announced wait as not approved, as
        // before; the merge at its read replaces them. A SIM whose reset is not deleted yet has
        // no saved history to merge.
        val dirty = stats.takeDirty { !isWritable(it.iccidHash) || it.iccidHash in resetPending }
        val infos = HashMap<BaselineKey, LearningInfo>()
        for (saved in dirty) {
            val info = infos.getOrPut(saved.key) { learningOf(saved.key) }
            putPending(saved, info, approved = isWritable(saved.key.iccidHash))
        }
        val lastPurge = lastPurgeMs
        if (lastPurge == null || now < lastPurge || now - lastPurge >= config.purgeIntervalMs) purgeLocked(now)
        // A bin that holds a sample whose held row is not deleted yet waits: a kill after the bin
        // write would restore the row and fold the sample a second time. Taken after the dirty bins,
        // so a fold that reached the statistics is always in this set. The bins of other keys go on.
        val awaitingHeldDelete = if (heldPersistence != null) gate.keysAwaitingHeldDelete() else emptySet()
        val batch = pending.entries
            .filter { (k, p) ->
                val hash = k.first.iccidHash
                hash !in resetPending && hash !in unrestored && (p.approved || isWritable(hash)) &&
                    k.first !in awaitingHeldDelete
            }
            .map { it.key to it.value }
        if (awaitingHeldDelete.isNotEmpty()) {
            binsHeldForHeldDelete.addAndGet(pending.keys.count { it.first in awaitingHeldDelete }.toLong())
        }
        if (batch.isEmpty()) {
            updatePendingCount()
            return SaveResult.NothingToSave(pending.size)
        }
        val rows = batch.map { (_, p) -> BinRows.toStored(p.saved, p.info, now) }
        val missingSims: Set<String> = try {
            persistence.upsert(rows)
            emptySet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: MissingSimRowsException) {
            // The bins of the SIMs that have a row are committed. Only the bins of a SIM with no
            // row yet wait, so a save never writes the whole batch again for one missing SIM.
            e.missingSims
        } catch (e: Exception) {
            saveFailures.incrementAndGet()
            updatePendingCount()
            return SaveResult.Failed(pending.size)
        }
        var written = 0
        for ((k, p) in batch) {
            if (k.first.iccidHash in missingSims) continue
            written++
            // A newer change of the same bin that came in meanwhile stays.
            if (pending[k] === p) pending.remove(k)
        }
        updatePendingCount()
        return if (written > 0) SaveResult.Saved(written, pending.size) else SaveResult.NothingToSave(pending.size)
    }

    /**
     * Merges the saved rows of the changed bins that are not checked yet, for the SIMs whose bins may
     * be written now. These are the bins of keys that samples made: new keys, and keys back after
     * an eviction. Point reads only, a few bins per key. A SIM whose read fails keeps its bins
     * unchecked, so they are not written; the next save reads them again.
     */
    private suspend fun mergeLocked() {
        stats.clearFreshKeys()
        val refs = stats.uncheckedDirtyBins { isWritable(it.iccidHash) && it.iccidHash !in resetPending }
        if (refs.isEmpty()) return
        for ((hash, simRefs) in refs.groupBy { it.key.iccidHash }) {
            val rows = readBins(hash, simRefs) ?: continue
            rows.forEach { stats.restore(it, fromStore = true) }
            simRefs.forEach { stats.markChecked(it) }
        }
    }

    /**
     * Reads the saved rows at [refs] of the SIM [hash]. Returns null when the store refused the read.
     * A row that does not decode, or that was not asked for, is counted and left out.
     */
    private suspend fun readBins(hash: String, refs: List<BinRef>): List<SavedBin>? {
        val wanted = refs.mapTo(HashSet()) { it.key to it.bin }
        val stored = refs.map { StoredBinRef(it.key.operatorPlmn.toString(), it.key.metric.key, it.key.clusterKey ?: "", it.bin) }
        val rows = try {
            persistence.loadBins(hash, stored)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadFailures.incrementAndGet()
            return null
        }
        val out = ArrayList<SavedBin>(rows.size)
        for (row in rows) {
            val saved = if (row.iccidHash == hash) BinRows.toSaved(row) else null
            if (saved == null || (saved.key to saved.bin) !in wanted) {
                invalidRows.incrementAndGet()
                continue
            }
            out.add(saved)
        }
        return out
    }

    /** Tries again the deletes of reset SIMs and the reads of SIMs that were not read. */
    private suspend fun retryLocked() {
        for (hash in resetPending.toList()) retryDelete(hash)
        val protect = HashSet<BaselineKey>()
        for (hash in unrestored.toList()) restoreSim(hash, Tally(), protect)
    }

    /**
     * Reads and restores the saved bins of [hash]. Returns false when the store refused the read;
     * then the SIM is marked as not read.
     *
     * The most recently saved keys restore first. A key restored in this pass (shared through
     * [protect]) is never evicted for a later one; when memory is full, the rest is deferred and
     * stays saved. Every key of the SIM in memory is then checked: all its saved rows were read.
     */
    private suspend fun restoreSim(hash: String, tally: Tally, protect: MutableSet<BaselineKey>): Boolean {
        if (hash in resetPending && retryDelete(hash) == null) {
            unrestored.add(hash)
            return false
        }
        val rows = try {
            persistence.load(hash)
        } catch (e: CancellationException) {
            unrestored.add(hash)
            throw e
        } catch (e: Exception) {
            loadFailures.incrementAndGet()
            unrestored.add(hash)
            return false
        }
        val latestSave = HashMap<BaselineKey, Long>()
        val valid = ArrayList<Pair<SavedBin, Long>>(rows.size)
        for (row in rows) {
            val saved = if (row.iccidHash == hash) BinRows.toSaved(row) else null
            if (saved == null) {
                tally.invalidRows++
                invalidRows.incrementAndGet()
                continue
            }
            valid.add(saved to row.updatedMs)
            latestSave.merge(saved.key, row.updatedMs, ::maxOf)
        }
        // Most recently saved key first; the bins of one key stay together.
        val ordered = valid
            .sortedWith(compareByDescending<Pair<SavedBin, Long>> { latestSave[it.first.key] ?: Long.MIN_VALUE }.thenBy { it.first.key.hashCode() })
            .map { it.first }
        stats.restoreBatch(ordered, protect).forEach { tally.add(it) }
        stats.markKeysChecked { it.isForSim(hash) }
        val wasUnrestored = unrestored.remove(hash)
        val removed = removePendingOf(hash, approvedToo = false)
        if (wasUnrestored || removed > 0) {
            // The waiting bins of this SIM that are not approved were taken before the merge (the
            // SIM was not read, or not announced yet). Queue the merged bins instead, so the save
            // holds the saved history plus the new samples. An approved waiting bin (an import, or
            // a full state taken before a failed save) already holds its history, so it stays.
            var queued = 0
            for (key in stats.keys().filter { it.isForSim(hash) }) {
                val info = learningOf(key)
                for (saved in stats.savedBins(key)) {
                    if (pending[saved.key to saved.bin]?.approved == true) continue
                    putPending(saved, info, approved = true)
                    queued++
                }
            }
            if (removed > queued) pendingDropped.addAndGet((removed - queued).toLong())
        }
        return true
    }

    /** Deletes the saved bins of a reset SIM. Returns the rows deleted, or null when it failed. */
    private suspend fun retryDelete(hash: String): Int? = try {
        val deleted = persistence.deleteSim(hash)
        resetPending.remove(hash)
        deleted
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        deleteFailures.incrementAndGet()
        null
    }

    /** Deletes the saved bins of SIMs that are not in the phone and were last saved too long ago. */
    private suspend fun purgeLocked(now: Long?): PurgeResult {
        if (now == null) return PurgeResult(0, 0, clockUnknown = true, failed = false)
        val lastUpdates = try {
            persistence.lastUpdates()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            purgeFailures.incrementAndGet()
            return PurgeResult(0, 0, clockUnknown = false, failed = true)
        }
        lastPurgeMs = now
        // A save time after the clock (a clock that was wrong) never counts as old.
        val cutoff = now - config.retentionMs
        var sims = 0
        var rows = 0
        var failed = false
        for ((hash, updatedMs) in lastUpdates) {
            if (hash in current || updatedMs > cutoff) continue
            try {
                rows += persistence.deleteSim(hash)
                sims++
                // A waiting bin of this SIM would bring it back for another retention time.
                removePendingOf(hash)
                resetPending.remove(hash)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                purgeFailures.incrementAndGet()
                failed = true
            }
        }
        rowsPurged.addAndGet(rows.toLong())
        return PurgeResult(sims, rows, clockUnknown = false, failed = failed)
    }

    private fun putPending(saved: SavedBin, info: LearningInfo, approved: Boolean) {
        val k = saved.key to saved.bin
        pending.remove(k)
        if (pending.size >= config.maxPendingBins) {
            val eldest = pending.keys.first()
            pending.remove(eldest)
            pendingDropped.incrementAndGet()
        }
        pending[k] = Pending(saved, info, approved)
    }

    /** True when a bin of [hash] taken now holds its full history: the SIM is current and was read. */
    private fun isWritable(hash: String): Boolean = started && hash in current && hash !in unrestored

    /** Removes the waiting bins of [hash]. Returns the number removed. */
    private fun removePendingOf(hash: String, approvedToo: Boolean = true): Int {
        val before = pending.size
        pending.entries.removeAll { (k, p) -> k.first.iccidHash == hash && (approvedToo || !p.approved) }
        return before - pending.size
    }

    private fun updatePendingCount() {
        pendingCount = pending.size
    }

    private fun learningOf(key: BaselineKey): LearningInfo {
        val view = stats.baseline(key)
        return LearningInfo(view.learning, view.daysOfData)
    }

    private fun plausibleNow(): Long? =
        nowMs().takeIf { it in BaselineStats.MIN_PLAUSIBLE_MS..BaselineStats.MAX_PLAUSIBLE_MS }
}
