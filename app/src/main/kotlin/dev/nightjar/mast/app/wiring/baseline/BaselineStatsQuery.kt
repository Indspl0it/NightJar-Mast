package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.MetricBinning
import dev.nightjar.mast.baseline.stats.MetricId
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.ConcurrentHashMap
import dev.nightjar.mast.baseline.stats.BaselineKey as StatsKey

/**
 * Serves the learned baselines of the baseline engine to the analyzers.
 *
 * A key maps to the engine key as follows. The slot becomes the ICCID hash of the SIM in it now,
 * the network text becomes a network, the metric ID (`id` or `id:qualifier`) becomes an engine
 * metric, and a non-empty area key becomes the cluster key. A value that does not map gives no
 * baseline, never a guess.
 *
 * Time bins: the engine gives one bin at a time. A weekday and hour bin (0 to 167, Monday 00:00
 * is 0, in the local zone) is read at its latest hour that is not in the future. The engine bin is
 * checked against the asked bin, so a daylight saving hour that does not exist gives no baseline.
 * [BaselineSnapshot.GLOBAL_BIN] gives a baseline only for a metric with one bin (for example per
 * week), because the engine keeps no all-hours summary of an hourly metric.
 *
 * The statistics are [MEDIAN], [MAD], [EWMA] (when known) and [SAMPLES] (the slots that the median
 * used). The update time is the time the snapshot was read, because the engine does not keep the
 * time of the last change.
 *
 * @param stats The baseline engine.
 * @param hashOf The ICCID hash of the SIM in a slot now, or null when not known.
 * @param zone The local time zone, the same one that the engine uses.
 * @param nowMs The clock, in UTC epoch milliseconds.
 */
class BaselineStatsQuery(
    private val stats: BaselineStats,
    private val hashOf: (SimSlot) -> String?,
    private val zone: () -> ZoneId,
    private val nowMs: () -> Long,
    private val areaLearned: (String) -> Boolean? = { null },
) : BaselineQuery {
    private class LearningCheck(val atMs: Long, val learning: Boolean)

    private val learningCache = ConcurrentHashMap<String, LearningCheck>()

    override fun snapshot(key: BaselineKey): BaselineSnapshot? {
        val hash = hashOf(key.sim) ?: return null
        val plmn = plmnOf(key.plmn) ?: return null
        val metric = metricOf(key.metric) ?: return null
        val cluster = key.areaKey.ifEmpty { null }
        val statsKey = runCatching { StatsKey(hash, plmn, metric, cluster) }.getOrNull() ?: return null
        val binning = metric.metric.binning
        val single = binning.binCount == 1
        val atMs: Long? = when {
            key.bin == BaselineSnapshot.GLOBAL_BIN -> if (single) null else return null
            key.bin >= binning.binCount -> return null
            single -> null
            else -> binStartMs(key.bin, binning) ?: return null
        }
        val view = runCatching { stats.baseline(statsKey, atMs) }.getOrNull() ?: return null
        val summary = view.summary ?: return null
        if (!single && view.bin != key.bin) return null
        val values = buildMap {
            put(MEDIAN, summary.median)
            put(MAD, summary.mad)
            summary.ewma?.let { put(EWMA, it) }
            put(SAMPLES, summary.slotsUsed.toDouble())
        }
        return BaselineSnapshot(
            sim = key.sim,
            plmn = key.plmn,
            metric = key.metric,
            areaKey = key.areaKey,
            bin = key.bin,
            stats = values,
            learningState = if (view.learning) STATE_LEARNING else STATE_READY,
            learningDays = view.daysOfData.coerceAtLeast(0),
            updatedMs = nowMs(),
        )
    }

    /**
     * True while the area where the phone is now is not learned: it was seen on fewer than 3
     * calendar days. A learned area answers false at once, whatever the baselines hold. When the
     * area is not known (no position and no tracking area, or the days are not read yet), the answer
     * falls back to the baselines: true until at least one baseline of the SIM has learned for long
     * enough. A slot with no known SIM, the device slot and a SIM with no baseline are learning. The
     * baseline answer is kept for [LEARNING_CHECK_MS], so the event path does not walk every key on
     * each call.
     */
    override fun learning(sim: SimSlot): Boolean {
        val hash = hashOf(sim) ?: return true
        areaLearned(hash)?.let { return !it }
        val now = nowMs()
        learningCache[hash]?.let { cached ->
            val age = now - cached.atMs
            if (age in 0 until LEARNING_CHECK_MS) return cached.learning
        }
        val learning = runCatching {
            stats.keys().asSequence()
                .filter { it.isForSim(hash) }
                .none { !stats.baseline(it).learning }
        }.getOrDefault(true)
        if (learningCache.size >= MAX_CACHED_SIMS) learningCache.clear()
        learningCache[hash] = LearningCheck(now, learning)
        return learning
    }

    /** The start of the latest hour of [bin] that is not after now, or null when it has none. */
    private fun binStartMs(bin: Int, binning: MetricBinning): Long? = runCatching {
        if (binning != MetricBinning.WEEKDAY_HOUR) return null
        val local = Instant.ofEpochMilli(nowMs()).atZone(zone())
        val day = DayOfWeek.of(bin / HOURS_PER_DAY + 1)
        var candidate = local.truncatedTo(ChronoUnit.HOURS)
            .with(TemporalAdjusters.previousOrSame(day))
            .withHour(bin % HOURS_PER_DAY)
        if (candidate.isAfter(local)) candidate = candidate.minusWeeks(1)
        candidate.toInstant().toEpochMilli()
    }.getOrNull()

    companion object {
        /** The median of the bin. */
        const val MEDIAN: String = "median"

        /** The median absolute deviation of the bin. */
        const val MAD: String = "mad"

        /** The slow moving average of past medians of the bin. */
        const val EWMA: String = "ewma"

        /** The number of slots that the median used. */
        const val SAMPLES: String = "n"

        /** The learning state of a baseline with too few days of data. */
        const val STATE_LEARNING: String = "learning"

        /** The learning state of a baseline that has learned for long enough. */
        const val STATE_READY: String = "ready"

        /** How long a learning answer is kept. */
        const val LEARNING_CHECK_MS: Long = 60_000L

        private const val MAX_CACHED_SIMS = 16
        private const val HOURS_PER_DAY = 24

        /** The network of `MCC-MNC` text, or null when it is not valid. */
        internal fun plmnOf(text: String): Plmn? {
            val parts = text.split('-')
            if (parts.size != 2) return null
            return runCatching { Plmn(parts[0], parts[1]) }.getOrNull()
        }

        /** The engine metric of `id` or `id:qualifier`, or null when it is not known or not valid. */
        internal fun metricOf(text: String): MetricId? {
            val id = text.substringBefore(':')
            val qualifier = if (':' in text) text.substringAfter(':') else null
            val metric = BaselineMetric.fromId(id) ?: return null
            return runCatching { MetricId(metric, qualifier) }.getOrNull()
        }
    }
}
