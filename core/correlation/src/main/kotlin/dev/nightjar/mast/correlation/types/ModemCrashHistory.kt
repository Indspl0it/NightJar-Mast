package dev.nightjar.mast.correlation.types

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.verdict.VerdictSignal

/**
 * The modem restarts seen per tower cluster, for the modem-crashed card.
 *
 * The first restart on a cluster is medium. A restart with another count key (another crash) on
 * the same cluster within [REPEAT_WINDOW_MS] after an earlier one is strong. The raise is a rule
 * step on the signal, so the incident detail shows why the class changed.
 *
 * A restart is a counted medium signal of the modem-crashed type whose signal key holds `restart`,
 * or whose count key comes from a crash ID. A restart without a known cluster or time is never
 * raised. The same restart seen again (a re-evaluation) is not a repeat. The history keeps at most
 * [maxClusters] clusters and [maxPerCluster] restarts per cluster; the oldest go first.
 * Thread-safe.
 */
public class ModemCrashHistory(
    private val maxClusters: Int = DEFAULT_MAX_CLUSTERS,
    private val maxPerCluster: Int = DEFAULT_MAX_PER_CLUSTER,
) {
    init {
        require(maxClusters >= 1 && maxPerCluster >= 2) { "The history must hold a cluster and two restarts." }
    }

    private val lock = Any()

    // Cluster key to (restart count key to first time in ms), in access order for eviction.
    private val restarts = LinkedHashMap<String, LinkedHashMap<String, Long>>(16, 0.75f, true)

    /**
     * Returns [signals] with each repeat restart raised to strong, and records every restart.
     *
     * @param clusterKey the cluster of the incident, or null when it is not known.
     */
    public fun reclassify(signals: List<VerdictSignal>, clusterKey: String?): List<VerdictSignal> {
        if (clusterKey == null) return signals
        return synchronized(lock) {
            signals.map { candidate ->
                if (!isRestart(candidate)) return@map candidate
                val atMs = candidate.signal.members.first().finding.tsEpochMs
                if (atMs <= 0L) return@map candidate
                // A crash ID names the crash. Without one, the first time tells two restarts apart.
                val key = candidate.countKey.takeIf { it.startsWith(CRASH_KEY_PREFIX) } ?: "${candidate.countKey}@$atMs"
                val seen = restarts.getOrPut(clusterKey) { LinkedHashMap() }
                val earlier = seen.any { (otherKey, otherMs) ->
                    otherKey != key && otherMs <= atMs && atMs - otherMs <= REPEAT_WINDOW_MS
                }
                record(clusterKey, seen, key, atMs)
                if (earlier) {
                    candidate.copy(signal = candidate.signal.raisedByRule(REPEAT_RULE_ID, SignalClass.STRONG))
                } else {
                    candidate
                }
            }
        }
    }

    /** Drops restarts older than [REPEAT_WINDOW_MS] before [nowMs]. */
    public fun prune(nowMs: Long): Unit = synchronized(lock) {
        val iterator = restarts.values.iterator()
        while (iterator.hasNext()) {
            val seen = iterator.next()
            seen.values.removeAll { nowMs - it > REPEAT_WINDOW_MS }
            if (seen.isEmpty()) iterator.remove()
        }
    }

    private fun record(clusterKey: String, seen: LinkedHashMap<String, Long>, key: String, atMs: Long) {
        val first = seen[key]
        if (first == null || atMs < first) seen[key] = atMs
        while (seen.size > maxPerCluster) {
            val oldest = seen.minByOrNull { it.value }?.key ?: break
            seen.remove(oldest)
        }
        while (restarts.size > maxClusters) {
            val eldest = restarts.keys.firstOrNull { it != clusterKey } ?: break
            restarts.remove(eldest)
        }
    }

    public companion object {
        /** A restart within 24 h after another one on the same cluster is a repeat. */
        public const val REPEAT_WINDOW_MS: Long = 24L * 60L * 60L * 1000L

        /** The rule ID of the raise, shown in the mapping path of the signal. */
        public const val REPEAT_RULE_ID: String = "modem_restart_repeat_same_cluster"

        public const val DEFAULT_MAX_CLUSTERS: Int = 256
        public const val DEFAULT_MAX_PER_CLUSTER: Int = 16

        /** True when [signal] is a counted medium restart of the modem-crashed type. */
        public fun isRestart(signal: VerdictSignal): Boolean {
            val source = signal.signal
            if (!source.countsForVerdict || signal.learningCapped) return false
            if (source.signalClass != SignalClass.MEDIUM) return false
            if (source.incidentType != IncidentType.MODEM_CRASHED) return false
            return signal.countKey.startsWith(CRASH_KEY_PREFIX) ||
                source.members.any { "restart" in it.finding.signalKey }
        }

        private const val CRASH_KEY_PREFIX = "crash:"
    }
}
