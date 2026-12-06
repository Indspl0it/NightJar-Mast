package dev.nightjar.mast.correlation.learning

import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The learning state of one metric on one SIM.
 *
 * @property learning true while the baseline is still learning what is normal.
 * @property daysCollected the distinct days of data the baseline holds.
 * @property daysRequired the days of data the baseline needs before it stops learning.
 */
public data class MetricLearning(
    public val learning: Boolean,
    public val daysCollected: Int,
    public val daysRequired: Int,
) {
    init {
        require(daysCollected >= 0) { "Days collected cannot be negative: $daysCollected" }
        require(daysRequired >= 1) { "Days required must be 1 or more: $daysRequired" }
    }
}

/**
 * The learning state of every metric of one SIM, for the "Learning your normal" status.
 *
 * @property sim the SIM slot.
 * @property metrics the state of each metric, by metric ID.
 */
public data class LearningState(
    public val sim: SimSlot,
    public val metrics: Map<String, MetricLearning>,
) {
    /** True when any metric of this SIM is still learning. */
    public val anyLearning: Boolean
        get() = metrics.values.any { it.learning }
}

/**
 * The learning settings.
 *
 * @property daysRequired the days of data each metric needs, by metric ID.
 * @property defaultDaysRequired the days for a metric not in [daysRequired]: 3.
 * @property alwaysShown the metrics that every known SIM shows, also before any data arrives. Each
 *   shows as learning from the first day. None by default.
 * @property maxKeys the most baseline keys kept. Over the limit, the key updated longest ago goes.
 */
public data class LearningConfig(
    public val daysRequired: Map<String, Int> = emptyMap(),
    public val defaultDaysRequired: Int = DEFAULT_DAYS_REQUIRED,
    public val alwaysShown: Set<String> = emptySet(),
    public val maxKeys: Int = DEFAULT_MAX_KEYS,
) {
    init {
        require(defaultDaysRequired >= 1) { "The default days must be 1 or more: $defaultDaysRequired" }
        require(daysRequired.values.all { it >= 1 }) { "Every metric needs 1 day or more: $daysRequired" }
        require(maxKeys >= 1) { "The key limit must be 1 or more: $maxKeys" }
    }

    /** The days of data that [metric] needs. */
    public fun daysFor(metric: String): Int = daysRequired[metric] ?: defaultDaysRequired

    public companion object {
        /**
         * 3 days. The same rule as the area learning and the baseline learning days: a metric is
         * learned after 3 distinct calendar days of data. A replay test keeps the three equal.
         */
        public const val DEFAULT_DAYS_REQUIRED: Int = 3

        /** The default key limit. */
        public const val DEFAULT_MAX_KEYS: Int = 4096
    }
}

/**
 * Follows the learning state of each baseline, per SIM, network and metric, and gives it as a
 * flow per SIM.
 *
 * Inputs are the baseline snapshots of the baseline engine and the SIM identity of each slot.
 * A baseline is ready only when its snapshot says so and it holds the required days; any other
 * state text, or no snapshot at all, counts as learning. When the SIM in a slot changes, the
 * learning of that slot starts again from zero days, and snapshots from before the change are
 * ignored. Other slots keep their state.
 *
 * Thread-safe: every change runs under one lock and publishes a new state map.
 */
public class LearningTracker(private val config: LearningConfig = LearningConfig()) {
    private data class Key(val sim: SimSlot, val metric: String, val plmn: String)

    private val lock = Any()
    private val snapshots = HashMap<Key, BaselineSnapshot>()
    private val simHashes = HashMap<SimSlot, String>()
    private val resetAtMs = HashMap<SimSlot, Long>()
    private val knownSims = sortedSetOf<SimSlot>(compareBy { it.index })
    private val mutableStates = MutableStateFlow<Map<SimSlot, LearningState>>(emptyMap())

    // Guarded by lock.
    private var dropped = 0L

    /**
     * The baseline keys removed because of [LearningConfig.maxKeys]. A removed key has no snapshot
     * again, so it reads as learning, which is the safe side.
     */
    public val droppedKeys: Long
        get() = synchronized(lock) { dropped }

    /** The learning state of every known SIM. */
    public val states: StateFlow<Map<SimSlot, LearningState>> = mutableStates.asStateFlow()

    /** The learning state of [sim] now. A SIM with no data shows its always-shown metrics as learning. */
    public fun stateOf(sim: SimSlot): LearningState = states.value[sim] ?: synchronized(lock) { buildState(sim) }

    /**
     * Takes the latest baseline snapshots. A snapshot replaces the older one of the same SIM,
     * network and metric. A snapshot older than the last SIM change of its slot is ignored.
     */
    public fun update(batch: Collection<BaselineSnapshot>) {
        synchronized(lock) {
            for (snapshot in batch) {
                val reset = resetAtMs[snapshot.sim]
                if (reset != null && snapshot.updatedMs < reset) continue
                val key = Key(snapshot.sim, snapshot.metric, snapshot.plmn)
                val old = snapshots[key]
                if (old == null || newer(snapshot, old)) snapshots[key] = snapshot
                knownSims += snapshot.sim
            }
            trim()
            publish()
        }
    }

    /**
     * Removes the baseline of [metric] on [sim] and network [plmn], for example when the baseline
     * engine no longer holds it (a data wipe). With no snapshot the metric reads as learning again.
     */
    public fun forget(sim: SimSlot, metric: String, plmn: String) {
        synchronized(lock) {
            if (snapshots.remove(Key(sim, metric, plmn)) != null) publish()
        }
    }

    /**
     * Records the SIM identity hash of [sim] at [atMs]. When it differs from the last one, the
     * learning of [sim] starts again; the first hash of a slot only records it.
     */
    public fun onSimIdentity(sim: SimSlot, iccidHash: String, atMs: Long) {
        require(iccidHash.isNotBlank()) { "A SIM identity hash cannot be blank" }
        synchronized(lock) {
            val previous = simHashes.put(sim, iccidHash)
            knownSims += sim
            if (previous != null && previous != iccidHash) {
                snapshots.keys.removeAll { it.sim == sim }
                resetAtMs[sim] = atMs
            }
            publish()
        }
    }

    /**
     * The learning state of [metric] on [sim] and network [plmn]. With a null [plmn] (network not
     * known) the metric is learning when the baseline of any network of that SIM is learning, or
     * when there is none. A network with no baseline is learning.
     */
    public fun learningOf(sim: SimSlot, metric: String, plmn: String?): MetricLearning = synchronized(lock) {
        val required = config.daysFor(metric)
        val candidates = snapshots
            .filterKeys { it.sim == sim && it.metric == metric && (plmn == null || it.plmn == plmn) }
            .values
        if (candidates.isEmpty()) return@synchronized MetricLearning(true, 0, required)
        val states = candidates.map { toLearning(it, required) }
        MetricLearning(
            learning = states.any { it.learning },
            daysCollected = states.minOf { it.daysCollected },
            daysRequired = required,
        )
    }

    private fun publish() {
        mutableStates.value = knownSims.associateWith { buildState(it) }
    }

    /** The state of [sim]: per metric, the network with the most days of data. */
    private fun buildState(sim: SimSlot): LearningState {
        val metrics = sortedMapOf<String, MetricLearning>()
        for (metric in config.alwaysShown) metrics[metric] = MetricLearning(true, 0, config.daysFor(metric))
        snapshots.filterKeys { it.sim == sim }.values.groupBy { it.metric }.forEach { (metric, perPlmn) ->
            val required = config.daysFor(metric)
            metrics[metric] = perPlmn.map { toLearning(it, required) }
                .maxWith(compareBy<MetricLearning> { !it.learning }.thenBy { it.daysCollected })
        }
        return LearningState(sim, metrics)
    }

    private fun toLearning(snapshot: BaselineSnapshot, required: Int): MetricLearning {
        val ready = snapshot.learningState.equals(READY, ignoreCase = true) && snapshot.learningDays >= required
        return MetricLearning(!ready, snapshot.learningDays, required)
    }

    private fun newer(candidate: BaselineSnapshot, old: BaselineSnapshot): Boolean =
        candidate.updatedMs > old.updatedMs ||
            (candidate.updatedMs == old.updatedMs && candidate.learningDays >= old.learningDays)

    private fun trim() {
        val excess = snapshots.size - config.maxKeys
        if (excess <= 0) return
        snapshots.entries.sortedBy { it.value.updatedMs }.take(excess).map { it.key }.forEach { snapshots.remove(it) }
        dropped += excess
    }

    private companion object {
        /** The state text of a baseline that finished learning. */
        const val READY = "ready"
    }
}
