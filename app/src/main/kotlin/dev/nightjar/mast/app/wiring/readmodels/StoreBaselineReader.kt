package dev.nightjar.mast.app.wiring.readmodels

import dev.nightjar.mast.app.wiring.readers.ReadTables
import dev.nightjar.mast.app.wiring.readers.reads
import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.BaselineReader
import dev.nightjar.mast.core.api.read.HourBand
import dev.nightjar.mast.core.api.read.HourCount
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.NormalBand
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.SignalBaseline
import dev.nightjar.mast.core.api.read.SignalMetric
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import java.time.Instant
import java.time.ZoneId

/**
 * [BaselineReader] on the stored identity requests and the stored radio samples.
 *
 * Identity requests per hour: the usual count of each hour of the day, and the counts of the last 7
 * days. The count of an hour is the number of identity request events of the SIM in that hour. An
 * hour counts as watched when NightJar stored radio data in it and the event store reaches back to
 * it, so an hour that the app did not watch is no zero. The event store reaches back no further than
 * the retention worker keeps events ([retentionDays], the Keep history choice). When it keeps fewer
 * days than the learning days of the baselines config ([learningDays]), the baseline stays
 * learning: it never invents a usual band. [IdentityRateMath] holds the rules.
 *
 * It reads once when a screen collects, after each change of the incident tables (an identity
 * request makes a finding) and at each [refreshOn] event. No timer runs.
 *
 * The usual signal of a cell comes from the stored samples of the last 6 hours in that cell
 * ([SignalMath]). A cell with too few samples has no baseline (null): a screen then shows the signal
 * without a usual range. It never invents a range.
 */
class StoreBaselineReader(
    private val events: EventStore,
    private val samples: SampleStore,
    private val changes: TableChanges,
    private val clock: () -> Long,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val refreshOn: Flow<Unit> = emptyFlow(),
    /** The learning days of the baselines config file. */
    private val learningDays: suspend () -> Int = { BaselineConfig.DEFAULT_LEARNING_DAYS },
    /** How many days the retention worker keeps raw events (the Keep history choice). */
    private val retentionDays: suspend () -> Int = { KeepHistoryPrefs.DEFAULT_RAW_DAYS },
    private val log: (String) -> Unit = {},
) : BaselineReader {

    override fun identityRequests(sim: SimSlot): Flow<IdentityRateBaseline> {
        ReadLimits.oneSim(sim)
        return changes.reads(ReadTables.INCIDENT, refreshOn) { read(sim) }
    }

    override fun signal(cellKey: String, sim: SimSlot): Flow<SignalBaseline?> {
        ReadLimits.oneSim(sim)
        require(CellKeys.isValid(cellKey)) { "A baseline needs a canonical cell key: $cellKey" }
        // Read when a screen collects and at each refresh event. The sample table changes every second,
        // so it is not observed: that would read thousands of rows each second.
        return merge(flowOf(Unit), refreshOn).map { readSignal(cellKey, sim) }.distinctUntilChanged()
    }

    private suspend fun readSignal(cellKey: String, sim: SimSlot): SignalBaseline? {
        val now = clock()
        val rows = try {
            samples.samples(sim, maxOf(0L, now - SignalMath.WINDOW_MS), now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("The signal samples of a cell could not be read (${e.javaClass.simpleName}).")
            throw e
        }
        return SignalMath.build(cellKey, sim, rows.filter { it.cellKey == cellKey })
    }

    private suspend fun read(sim: SimSlot): IdentityRateBaseline {
        val now = clock()
        val from = maxOf(0L, now - IdentityRateMath.WINDOW_MS)
        val oldest = events.query(EventQuery(from, now, sims = setOf(sim), limit = 1)).firstOrNull()
        val times = ArrayList<Long>()
        var after = -1L
        var pages = 0
        while (pages < MAX_PAGES) {
            val page = events.query(
                EventQuery(from, now, sims = setOf(sim), types = setOf(EventType.IDENTITY_REQUESTED), afterSeq = after, limit = PAGE),
            )
            page.forEach { event -> if (event.ts_wall_ms > 0) times += event.ts_wall_ms }
            if (page.size < PAGE) break
            after = page.last().seq
            pages++
        }
        if (pages >= MAX_PAGES) {
            log("Identity request counts stop at ${MAX_PAGES * PAGE} events in 7 days; the newest are not counted.")
        }
        val watched = samples.activeBuckets(sim, from, now + 1, IdentityRateMath.HOUR_MS)
        val keptDays = retentionDays().coerceAtLeast(0)
        // Retention removes events older than the kept days. Events that an incident pins stay, but
        // the hours around them are gone, so the coverage never starts before the retention cut.
        val retentionCut = maxOf(0L, now - keptDays * IdentityRateMath.DAY_MS)
        return IdentityRateMath.build(
            sim = sim,
            requestTimesMs = times,
            watchedHourStarts = watched,
            coverageStartMs = oldest?.ts_wall_ms?.takeIf { it > 0 }?.let { maxOf(it, retentionCut) },
            nowMs = now,
            zone = zone(),
            learningDaysNeeded = learningDays(),
            historyDays = keptDays,
        )
    }

    companion object {
        private const val PAGE: Int = 5_000
        private const val MAX_PAGES: Int = 4
    }
}

/** The rules of the identity request baseline. Pure, for tests. */
object IdentityRateMath {
    const val HOUR_MS: Long = 3_600_000L
    const val DAY_MS: Long = 24 * HOUR_MS
    const val WINDOW_HOURS: Int = 168
    const val WINDOW_MS: Long = WINDOW_HOURS * HOUR_MS

    /** An hour of the day needs at least this many watched hours before it has a usual band. */
    const val MIN_HOURS_FOR_BAND: Int = 3

    /**
     * Builds the baseline of [sim].
     *
     * - observed: one count for each watched hour of the last 168 hours (an hour with a request is
     *   always listed). An hour that NightJar did not watch is left out, never a zero. A request
     *   before the coverage start is not counted: the other events of its hour are gone.
     * - learning days: the distinct local days that have a watched hour.
     * - learning: true while the learning days are fewer than [learningDaysNeeded], and always when
     *   the store keeps fewer days of events ([historyDays]) than that, because enough history can
     *   then never exist. The baseline never invents a usual band.
     * - normal: while learning, empty. Else, for each hour of the day with at least
     *   [MIN_HOURS_FOR_BAND] watched hours, the range from the lower to the upper quartile of the counts.
     *
     * @param requestTimesMs the times of the identity requests, in any order. A time outside the window is ignored.
     * @param watchedHourStarts the starts of the hours with stored radio data, aligned to whole hours.
     * @param coverageStartMs the time from which the stored events are complete (the oldest stored
     *   event, not before the retention cut), or null when none. Hours before it are not watched.
     * @param historyDays how many days of events the store keeps.
     */
    @Suppress("LongParameterList")
    fun build(
        sim: SimSlot,
        requestTimesMs: List<Long>,
        watchedHourStarts: List<Long>,
        coverageStartMs: Long?,
        nowMs: Long,
        zone: ZoneId,
        learningDaysNeeded: Int,
        historyDays: Int = WINDOW_HOURS / 24,
    ): IdentityRateBaseline {
        val lastHour = Math.floorDiv(nowMs, HOUR_MS) * HOUR_MS
        val firstHour = lastHour - (WINDOW_HOURS - 1) * HOUR_MS
        val coverageHour = coverageStartMs?.let { Math.floorDiv(it, HOUR_MS) * HOUR_MS }
        val counts = IntArray(WINDOW_HOURS)
        for (time in requestTimesMs) {
            if (coverageHour != null && time < coverageHour) continue
            val index = Math.floorDiv(time - firstHour, HOUR_MS)
            if (index in 0 until WINDOW_HOURS) counts[index.toInt()]++
        }
        val watched = BooleanArray(WINDOW_HOURS)
        if (coverageHour != null) {
            for (start in watchedHourStarts) {
                val index = Math.floorDiv(start - firstHour, HOUR_MS)
                if (index in 0 until WINDOW_HOURS && start >= coverageHour) watched[index.toInt()] = true
            }
        }
        val observed = ArrayList<HourCount>()
        for (index in 0 until WINDOW_HOURS) {
            val start = firstHour + index * HOUR_MS
            if (start >= 0 && (watched[index] || counts[index] > 0)) {
                observed += HourCount(startMs = start, count = counts[index])
            }
        }
        val days = observed.map { Instant.ofEpochMilli(it.startMs).atZone(zone).toLocalDate() }.toSet()
        val learning = days.size < learningDaysNeeded || historyDays < learningDaysNeeded
        val normal = if (learning) emptyList() else bands(observed, zone)
        return IdentityRateBaseline(
            sim = sim,
            normal = normal,
            observed = observed,
            learningDays = days.size,
            learning = learning,
        )
    }

    private fun bands(observed: List<HourCount>, zone: ZoneId): List<HourBand> {
        val byHour = observed.groupBy { Instant.ofEpochMilli(it.startMs).atZone(zone).hour }
        return byHour.entries.sortedBy { it.key }.mapNotNull { (hour, hours) ->
            if (hours.size < MIN_HOURS_FOR_BAND) return@mapNotNull null
            val sorted = hours.map { it.count.toDouble() }.sorted()
            HourBand(hour = hour, band = NormalBand(low = quantile(sorted, 0.25), high = quantile(sorted, 0.75)))
        }
    }

    /** The nearest-rank quantile [q] of [sorted], which is not empty. */
    private fun quantile(sorted: List<Double>, q: Double): Double {
        val rank = Math.ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }
}

/** The rules of the usual signal range of one cell. Pure, for tests. */
object SignalMath {
    /** The samples of this long before now make the baseline. */
    const val WINDOW_MS: Long = 6 * 60 * 60_000L

    /** A cell with fewer samples than this has no baseline. */
    const val MIN_SAMPLES: Int = 30

    /**
     * The usual range of each signal measure of [rows], the samples of one cell: from the 10th to the
     * 90th percentile. A measure with fewer than [MIN_SAMPLES] values has no band. Null when [rows]
     * has fewer than [MIN_SAMPLES] samples or no measure has a band.
     */
    fun build(cellKey: String, sim: SimSlot, rows: List<CellSample>): SignalBaseline? {
        if (rows.size < MIN_SAMPLES) return null
        val bands = LinkedHashMap<SignalMetric, NormalBand>()
        band(rows.mapNotNull { it.rsrp })?.let { bands[SignalMetric.RSRP] = it }
        band(rows.mapNotNull { it.rsrq })?.let { bands[SignalMetric.RSRQ] = it }
        band(rows.mapNotNull { it.sinr })?.let { bands[SignalMetric.SINR] = it }
        if (bands.isEmpty()) return null
        return SignalBaseline(cellKey = cellKey, sim = sim, bands = bands, sampleCount = rows.size)
    }

    private fun band(values: List<Double>): NormalBand? {
        val finite = values.filter { it.isFinite() }
        if (finite.size < MIN_SAMPLES) return null
        val sorted = finite.sorted()
        return NormalBand(low = percentile(sorted, 0.10), high = percentile(sorted, 0.90))
    }

    private fun percentile(sorted: List<Double>, q: Double): Double {
        val rank = Math.ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }
}
