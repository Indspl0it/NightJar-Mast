package dev.nightjar.mast.baseline.stats

import java.time.DateTimeException
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The result of one sample addition. */
enum class AddResult {
    /** The sample (or at least one part of an exposure interval) was stored. */
    ACCEPTED,

    /** The sample time was after the clock time. */
    DROPPED_FUTURE,

    /** The sample time was before the kept weeks. */
    DROPPED_STALE,

    /** A value was not valid, or the call does not apply to the kind of the metric. */
    DROPPED_INVALID,

    /** The clock time or the time zone was not plausible. */
    DROPPED_CLOCK_UNKNOWN,
}

/** The result of one restore. */
enum class RestoreResult {
    /** The saved bin was merged into memory. */
    RESTORED,

    /** This bin of this key was restored before in this process. Nothing changed. */
    ALREADY_RESTORED,

    /** The data or the bin number was not valid. Nothing changed. The rejection is counted. */
    REJECTED,

    /**
     * Memory was full of keys restored in the same pass, so the key was not made. Nothing changed.
     * The bin stays saved and merges when its key comes back. Only [BaselineStats.restoreBatch]
     * gives this result.
     */
    DEFERRED,
}

/**
 * One bin of one key, as the store names it.
 *
 * @property key The key.
 * @property bin The stored bin: 0 to 167, or [SavedBin.GLOBAL_BIN] for a bin that covers the week.
 */
data class BinRef(val key: BaselineKey, val bin: Int)

/**
 * Learns per-key baselines in weekday and hour bins over the last 4 weeks, and answers
 * significance queries.
 *
 * - Each key holds a fixed number of slots: bins x 4 weeks. The number of keys is capped by
 *   [BaselineConfig.maxKeys]. Every dropped sample and removed key is counted in [counters].
 * - A bin value is a rate per metric unit (count and amount metrics) or a proportion (ratio
 *   metrics). The slot of the hour (or week) that a query is about is left out of that query.
 * - Time comes only from [nowMs] and [zone]. A sample after the clock time, or before the kept
 *   weeks, is dropped. Slots with a week after the current week (left by a clock that was wrong)
 *   are not used, and the next sample for that slot replaces them.
 * - Insufficient data gives [BaselineStatus.UNKNOWN], never a "normal" value.
 *
 * Durability: memory only. The store layer reads changed bins with [takeDirty] and saves them,
 * and gives them back with [restore] after a restart. A process kill or power loss keeps only
 * what the store committed. Restored data merges with samples that came in first, and the same
 * bin is never restored twice in one process.
 *
 * Eviction: a key made by a sample (new, or back after an eviction) has every bin unchecked.
 * [takeDirty] never gives an unchecked bin. The store first merges the saved row of each such bin
 * ([uncheckedDirtyBins], [restore] with `fromStore`, [markChecked]), so a key that comes back
 * after an eviction never replaces its saved weeks with the few samples since. Eviction takes the
 * oldest key with no unsaved change first.
 *
 * This class is safe to call from many threads.
 *
 * @param config The settings.
 * @param nowMs The clock, in UTC epoch milliseconds.
 * @param zone The local time zone that maps time to weekday and hour bins.
 */
class BaselineStats(
    private val config: BaselineConfig = BaselineConfig(),
    private val nowMs: () -> Long,
    private val zone: () -> ZoneId,
) {
    private val lock = Any()

    // Insertion order is update order: the first key is the key updated longest ago.
    private val states = LinkedHashMap<BaselineKey, KeyState>()
    private var evictedKeys = 0L
    private var droppedFuture = 0L
    private var droppedStale = 0L
    private var droppedInvalid = 0L
    private var droppedClockUnknown = 0L
    private var droppedSplitBudget = 0L
    private var saturated = 0L
    private var rejectedRestores = 0L
    private var evictedUnsavedKeys = 0L
    private var deferredRestores = 0L

    // Keys made by a sample since the last clearFreshKeys. Written under lock, read without it.
    @Volatile
    private var freshKeyCount = 0

    /** The current time and its position, read once per call. */
    private class Now(val ms: Long, val zone: ZoneId, val week: Long) {
        val firstWeek: Long get() = week - (BaselineStats.WEEKS_KEPT - 1)
    }

    /**
     * Adds [amount] events (count metric) or [amount] units (amount metric, for example bytes) at
     * [atMs]. Zero is accepted and changes nothing.
     */
    fun addCount(key: BaselineKey, atMs: Long, amount: Long = 1L): AddResult = synchronized(lock) {
        val kind = key.metric.metric.kind
        if (kind == MetricKind.RATIO || amount < 0L) return@synchronized drop(AddResult.DROPPED_INVALID)
        val now = readNow() ?: return@synchronized drop(AddResult.DROPPED_CLOCK_UNKNOWN)
        val position = when (val placement = place(atMs, now)) {
            is Placement.Dropped -> return@synchronized placement.reason
            is Placement.At -> placement.position
        }
        if (amount == 0L) return@synchronized AddResult.ACCEPTED
        store(key, position.binFor(key.metric.metric.binning), position.week, amount, 0L, now)
        AddResult.ACCEPTED
    }

    /**
     * Adds [successes] out of [trials] at [atMs] for a ratio metric. [trials] must be 1 or more and
     * [successes] from 0 to [trials].
     */
    fun addTrials(key: BaselineKey, atMs: Long, successes: Long, trials: Long): AddResult = synchronized(lock) {
        if (key.metric.metric.kind != MetricKind.RATIO || trials < 1L || successes < 0L || successes > trials) {
            return@synchronized drop(AddResult.DROPPED_INVALID)
        }
        val now = readNow() ?: return@synchronized drop(AddResult.DROPPED_CLOCK_UNKNOWN)
        val position = when (val placement = place(atMs, now)) {
            is Placement.Dropped -> return@synchronized placement.reason
            is Placement.At -> placement.position
        }
        store(key, position.binFor(key.metric.metric.binning), position.week, successes, trials, now)
        AddResult.ACCEPTED
    }

    /**
     * Adds observed time from [fromMs] (inclusive) to [toMs] (exclusive) for a count or amount
     * metric. For an idle-minute metric, pass idle time only. The interval is split at local bin
     * boundaries. Parts before the kept weeks or after the clock time are cut off.
     */
    fun addExposure(key: BaselineKey, fromMs: Long, toMs: Long): AddResult = synchronized(lock) {
        val metric = key.metric.metric
        if (metric.kind == MetricKind.RATIO || toMs <= fromMs) return@synchronized drop(AddResult.DROPPED_INVALID)
        val now = readNow() ?: return@synchronized drop(AddResult.DROPPED_CLOCK_UNKNOWN)
        val windowStart = BinCalendar.weekStartMs(now.firstWeek, now.zone)
        if (fromMs > now.ms + config.futureToleranceMs) return@synchronized drop(AddResult.DROPPED_FUTURE)
        if (toMs <= windowStart) return@synchronized drop(AddResult.DROPPED_STALE)
        val start = max(fromMs, windowStart)
        val end = min(toMs, now.ms)
        if (end <= start) return@synchronized drop(AddResult.DROPPED_FUTURE)
        var t = start
        var steps = 0
        var stored = false
        while (t < end) {
            if (steps >= MAX_SPLIT_STEPS) {
                droppedSplitBudget++
                break
            }
            val next = min(BinCalendar.nextBoundary(t, now.zone, metric.binning), end)
            val position = BinCalendar.position(t, now.zone)
            if (position.week in now.firstWeek..now.week) {
                store(key, position.binFor(metric.binning), position.week, 0L, next - t, now)
                stored = true
            }
            t = next
            steps++
        }
        if (stored) AddResult.ACCEPTED else drop(AddResult.DROPPED_STALE)
    }

    /**
     * Returns the baseline of [key] for the bin of [atMs] (default: now). [atMs] must lie in the
     * kept weeks and not after the clock time.
     */
    fun baseline(key: BaselineKey, atMs: Long? = null): BaselineView = synchronized(lock) {
        val now = readNow() ?: return@synchronized emptyView(key, UnknownReason.CLOCK_UNKNOWN, 0)
        val state = states[key] ?: return@synchronized emptyView(key, UnknownReason.NO_DATA, 0)
        val days = state.daysOfData(now.firstWeek, now.week)
        val at = atMs ?: now.ms
        if (at > now.ms + config.futureToleranceMs || at < now.ms - MAX_AGE_MS) {
            return@synchronized emptyView(key, UnknownReason.INVALID_INPUT, days)
        }
        val position = BinCalendar.position(at, now.zone)
        if (position.week !in now.firstWeek..now.week) {
            return@synchronized emptyView(key, UnknownReason.INVALID_INPUT, days)
        }
        val bin = position.binFor(key.metric.metric.binning)
        val values = state.binValues(bin, now.firstWeek, now.week, position.week, config)
        val learning = days < config.learningDays
        if (values.size < config.minSlots) {
            return@synchronized BaselineView(key, bin, learning, days, null, UnknownReason.NO_DATA, config)
        }
        val median = RobustStats.median(values)
        val mad = RobustStats.mad(values)
        if (!median.isFinite() || !mad.isFinite()) {
            return@synchronized BaselineView(key, bin, learning, days, null, UnknownReason.NUMERIC_FAILURE, config)
        }
        val floor = when (key.metric.metric.kind) {
            MetricKind.RATIO -> config.minExpectedRatio
            MetricKind.COUNT, MetricKind.AMOUNT -> config.minExpectedRate
        }
        val scale = maxOf(RobustStats.MAD_TO_SIGMA * mad, config.minRelativeScale * abs(median), floor)
        val ewmaWeek = state.ewmaWeeks[bin]
        val ewma = state.ewma[bin].takeIf { it.isFinite() && ewmaWeek != KeyState.EMPTY_WEEK && ewmaWeek <= now.week }
        val summary = BinSummary(
            median = median,
            mad = mad,
            scale = scale,
            lower = max(0.0, median - config.bandWidth * scale),
            upper = median + config.bandWidth * scale,
            ewma = ewma,
            slotsUsed = values.size,
        )
        BaselineView(key, bin, learning, days, summary, null, config)
    }

    /** Returns the keys held now, in update order (oldest first). */
    fun keys(): List<BaselineKey> = synchronized(lock) { states.keys.toList() }

    /** Removes every key that matches [predicate]. Returns the number removed. */
    fun removeKeys(predicate: (BaselineKey) -> Boolean): Int = synchronized(lock) {
        val doomed = states.keys.filter(predicate)
        doomed.forEach { states.remove(it) }
        doomed.size
    }

    /** Returns the counters. */
    fun counters(): BaselineCounters = synchronized(lock) {
        BaselineCounters(
            keys = states.size,
            evictedKeys = evictedKeys,
            droppedFuture = droppedFuture,
            droppedStale = droppedStale,
            droppedInvalid = droppedInvalid,
            droppedClockUnknown = droppedClockUnknown,
            droppedSplitBudget = droppedSplitBudget,
            saturated = saturated,
            rejectedRestores = rejectedRestores,
            evictedUnsavedKeys = evictedUnsavedKeys,
            deferredRestores = deferredRestores,
        )
    }

    /**
     * Returns every changed bin, encoded for the store, and marks them clean. A bin removed with its
     * key is not returned. An unchecked bin is returned only when [takeUnchecked] is true for its
     * key; else it stays changed until [markChecked] (after the store merged its saved row), so it
     * is never written without its saved history. The store passes true for SIMs whose bins it
     * holds back anyway (not read, not announced), and replaces them after the merge.
     */
    fun takeDirty(takeUnchecked: (BaselineKey) -> Boolean = { false }): List<SavedBin> = synchronized(lock) {
        val out = ArrayList<SavedBin>()
        for ((key, state) in states) {
            val unchecked = takeUnchecked(key)
            for (bin in 0 until state.binCount) {
                if (!state.dirty[bin] || !(state.checked[bin] || unchecked)) continue
                out.add(SavedBin(key, storedBin(key, bin), BinCodec.encode(state, bin)))
                state.dirty[bin] = false
            }
        }
        out
    }

    /** Returns the changed bins that are not checked yet, of the keys that match [include]. */
    fun uncheckedDirtyBins(include: (BaselineKey) -> Boolean): List<BinRef> = synchronized(lock) {
        val out = ArrayList<BinRef>()
        for ((key, state) in states) {
            if (!include(key)) continue
            for (bin in 0 until state.binCount) {
                if (state.dirty[bin] && !state.checked[bin]) out.add(BinRef(key, storedBin(key, bin)))
            }
        }
        out
    }

    /**
     * Returns true when [ref] is held and its saved row is merged or known to not exist. A key that
     * is not held is not checked.
     */
    fun isChecked(ref: BinRef): Boolean = synchronized(lock) {
        val state = states[ref.key] ?: return@synchronized false
        val bin = binIndex(ref.key, ref.bin) ?: return@synchronized false
        state.checked[bin]
    }

    /**
     * Marks [ref] as checked: its saved row is merged, or the store has none. A key that is not
     * held, or a bin number that is not valid, changes nothing.
     */
    fun markChecked(ref: BinRef): Unit = synchronized(lock) {
        val state = states[ref.key] ?: return@synchronized
        val bin = binIndex(ref.key, ref.bin) ?: return@synchronized
        state.checked[bin] = true
    }

    /**
     * Marks every bin of every held key that matches [predicate] as checked. The store calls it
     * after it read all saved bins of a SIM. Returns the number of keys marked.
     */
    fun markKeysChecked(predicate: (BaselineKey) -> Boolean): Int = synchronized(lock) {
        var marked = 0
        for ((key, state) in states) {
            if (!predicate(key)) continue
            state.checked.fill(true)
            marked++
        }
        marked
    }

    /**
     * Returns the number of keys that samples made since the last [clearFreshKeys]. It reads no lock,
     * so a caller can check it on each sample at no cost.
     */
    fun freshKeys(): Int = freshKeyCount

    /** Sets the count of [freshKeys] back to 0. */
    fun clearFreshKeys(): Unit = synchronized(lock) { freshKeyCount = 0 }

    /** Returns every bin of [key] that holds data, encoded for the store. Dirty marks stay. */
    fun savedBins(key: BaselineKey): List<SavedBin> = synchronized(lock) {
        val state = states[key] ?: return@synchronized emptyList()
        (0 until state.binCount)
            .filter { !state.isBinEmpty(it) }
            .map { SavedBin(key, storedBin(key, it), BinCodec.encode(state, it)) }
    }

    /**
     * Merges a saved bin into memory. For each weekly slot: the same week adds up (memory holds
     * only samples from after the restart, or since the key came back), else the later week that
     * is not after the current week wins. The drift average with the later fold week wins.
     *
     * @param fromStore True when [saved] is the row the store holds for this bin. The bin is then
     *   checked too (see [takeDirty]). False for an imported bin.
     */
    fun restore(saved: SavedBin, fromStore: Boolean = false): RestoreResult = synchronized(lock) {
        restoreLocked(saved, fromStore, protect = null)
    }

    /**
     * Restores the saved rows of the store, in order, as one pass. A key that a bin of this pass (or
     * of an earlier pass that shares [protect]) restored is never evicted to make room for a later
     * key: that later key is [RestoreResult.DEFERRED] instead. So pass the rows with the most
     * recently saved keys first. Every restored bin is checked.
     *
     * @param protect The keys restored so far in this pass. Keys restored here are added.
     * @return One result per bin, in the order of [bins].
     */
    fun restoreBatch(bins: List<SavedBin>, protect: MutableSet<BaselineKey>): List<RestoreResult> = synchronized(lock) {
        bins.map { saved ->
            val result = restoreLocked(saved, fromStore = true, protect = protect)
            if (result == RestoreResult.RESTORED || result == RestoreResult.ALREADY_RESTORED) protect.add(saved.key)
            result
        }
    }

    private fun restoreLocked(saved: SavedBin, fromStore: Boolean, protect: Set<BaselineKey>?): RestoreResult {
        val metric = saved.key.metric.metric
        val bin = binIndex(saved.key, saved.bin)
        val record = BinCodec.decode(saved.data)
        if (bin == null || record == null || !recordFits(record, metric.kind)) {
            rejectedRestores++
            return RestoreResult.REJECTED
        }
        val existing = states[saved.key]
        // A checked bin holds its saved row already; a later row of the store is a save of this
        // memory, so merging it would count the same samples twice. An imported bin wins over
        // nothing that was restored before. A bin restored from an import but not checked yet
        // still takes its saved row once.
        if (existing != null && (if (fromStore) existing.checked[bin] else existing.restored[bin])) {
            return RestoreResult.ALREADY_RESTORED
        }
        val currentWeek = readNow()?.week
        val state = existing ?: newState(saved.key, protect) ?: run {
            deferredRestores++
            return RestoreResult.DEFERRED
        }
        for (j in 0 until KeyState.WEEKS) {
            val index = bin * KeyState.WEEKS + j
            mergeSlot(state, index, record.weeks[j], record.counts[j], record.exposures[j], currentWeek)
        }
        val liveWeek = state.ewmaWeeks[bin]
        val savedIsUsable = !record.ewma.isNaN() && (currentWeek == null || record.ewmaWeek <= currentWeek)
        val liveIsUsable = !state.ewma[bin].isNaN() && (currentWeek == null || liveWeek <= currentWeek)
        if (savedIsUsable && (!liveIsUsable || record.ewmaWeek > liveWeek)) {
            state.ewma[bin] = record.ewma
            state.ewmaWeeks[bin] = record.ewmaWeek
        }
        state.restored[bin] = true
        if (fromStore) state.checked[bin] = true
        return RestoreResult.RESTORED
    }

    /** Maps a stored bin number to the bin index of [key], or null when it is not valid. */
    private fun binIndex(key: BaselineKey, storedBin: Int): Int? {
        val binning = key.metric.metric.binning
        return when (binning) {
            MetricBinning.WEEKDAY_HOUR -> storedBin.takeIf { it in 0 until binning.binCount }
            MetricBinning.WEEK -> if (storedBin == SavedBin.GLOBAL_BIN) 0 else null
        }
    }

    private fun mergeSlot(state: KeyState, index: Int, week: Long, count: Long, exposure: Long, currentWeek: Long?) {
        if (week == KeyState.EMPTY_WEEK) return
        val liveWeek = state.weeks[index]
        val savedFuture = currentWeek != null && week > currentWeek
        when {
            liveWeek == KeyState.EMPTY_WEEK -> if (!savedFuture) setSlot(state, index, week, count, exposure)
            liveWeek == week -> {
                state.counts[index] = KeyState.saturatingAdd(state.counts[index], count)
                state.exposures[index] = KeyState.saturatingAdd(state.exposures[index], exposure)
            }
            week > liveWeek && !savedFuture -> setSlot(state, index, week, count, exposure)
            // Else the live slot is later, or the saved week came from a wrong clock: keep live.
            else -> Unit
        }
    }

    private fun setSlot(state: KeyState, index: Int, week: Long, count: Long, exposure: Long) {
        state.weeks[index] = week
        state.counts[index] = count
        state.exposures[index] = exposure
    }

    private fun recordFits(record: BinRecord, kind: MetricKind): Boolean =
        kind != MetricKind.RATIO || (0 until KeyState.WEEKS).all { record.counts[it] <= record.exposures[it] }

    private fun storedBin(key: BaselineKey, bin: Int): Int = when (key.metric.metric.binning) {
        MetricBinning.WEEKDAY_HOUR -> bin
        MetricBinning.WEEK -> SavedBin.GLOBAL_BIN
    }

    private fun store(key: BaselineKey, bin: Int, week: Long, countDelta: Long, exposureDelta: Long, now: Now) {
        val existing = states.remove(key)
        val state = if (existing != null) {
            // Re-insert, so that the most recently updated key is last.
            states[key] = existing
            existing
        } else {
            // A key made by a sample is new, or back after an eviction. Its bins stay unchecked
            // until the store merged their saved rows.
            freshKeyCount++
            newState(key, protect = null) ?: return
        }
        saturated += state.add(bin, week, countDelta, exposureDelta, now.week, config)
    }

    /**
     * Makes the state of [key], and evicts keys while the cap is reached. Eviction takes the oldest
     * key with no unsaved change first, then the oldest key. A key in [protect] is never evicted.
     * Returns null only when every held key is in [protect].
     */
    private fun newState(key: BaselineKey, protect: Set<BaselineKey>?): KeyState? {
        while (states.size >= config.maxKeys) {
            var victim: BaselineKey? = null
            var unsavedVictim: BaselineKey? = null
            for ((candidate, candidateState) in states) {
                if (protect != null && candidate in protect) continue
                if (!candidateState.isDirty()) {
                    victim = candidate
                    break
                }
                if (unsavedVictim == null) unsavedVictim = candidate
            }
            val chosen = victim ?: unsavedVictim ?: return null
            if (victim == null) evictedUnsavedKeys++
            states.remove(chosen)
            evictedKeys++
        }
        val state = KeyState(key.metric.metric)
        states[key] = state
        return state
    }

    /** Where a sample goes: a bin position, or the reason it is dropped. */
    private sealed interface Placement {
        class At(val position: BinPosition) : Placement
        class Dropped(val reason: AddResult) : Placement
    }

    /** Places a sample time [atMs]. A drop is counted here. */
    private fun place(atMs: Long, now: Now): Placement {
        if (atMs > now.ms + config.futureToleranceMs) return Placement.Dropped(drop(AddResult.DROPPED_FUTURE))
        // Checked before any calendar math, so extreme times never reach java.time.
        if (atMs < now.ms - MAX_AGE_MS) return Placement.Dropped(drop(AddResult.DROPPED_STALE))
        val position = BinCalendar.position(atMs, now.zone)
        return when {
            position.week > now.week -> Placement.Dropped(drop(AddResult.DROPPED_FUTURE))
            position.week < now.firstWeek -> Placement.Dropped(drop(AddResult.DROPPED_STALE))
            else -> Placement.At(position)
        }
    }

    private fun drop(reason: AddResult): AddResult {
        when (reason) {
            AddResult.DROPPED_FUTURE -> droppedFuture++
            AddResult.DROPPED_STALE -> droppedStale++
            AddResult.DROPPED_INVALID -> droppedInvalid++
            AddResult.DROPPED_CLOCK_UNKNOWN -> droppedClockUnknown++
            AddResult.ACCEPTED -> Unit
        }
        return reason
    }

    /** Reads the clock and the zone once. Returns null when either is not plausible. */
    private fun readNow(): Now? {
        val ms = nowMs()
        if (ms !in MIN_PLAUSIBLE_MS..MAX_PLAUSIBLE_MS) return null
        return try {
            val z = zone()
            Now(ms, z, BinCalendar.position(ms, z).week)
        } catch (e: DateTimeException) {
            null
        }
    }

    private fun emptyView(key: BaselineKey, reason: UnknownReason, days: Int): BaselineView =
        BaselineView(key, bin = -1, learning = days < config.learningDays, daysOfData = days, summary = null, baseReason = reason, config = config)

    companion object {
        /** The weeks of slots kept per bin: 4 weeks, so 28 days. */
        const val WEEKS_KEPT: Int = 4

        /** The earliest plausible clock time: 2020-01-01 00:00 UTC. */
        const val MIN_PLAUSIBLE_MS: Long = 1_577_836_800_000L

        /** The latest plausible clock time: 2200-01-01 00:00 UTC. */
        const val MAX_PLAUSIBLE_MS: Long = 7_258_118_400_000L

        /** One exposure interval is split into at most this many bin parts (4 weeks of hours, plus margin). */
        const val MAX_SPLIT_STEPS: Int = WEEKS_KEPT * BinCalendar.WEEKDAY_HOUR_BINS + 48

        // A sample older than this can never land in the kept weeks.
        private const val MAX_AGE_MS: Long = (WEEKS_KEPT + 1) * BinCalendar.WEEK_MS
    }
}
