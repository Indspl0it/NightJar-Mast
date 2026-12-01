package dev.nightjar.mast.correlation.group

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * Groups findings into incident groups by SIM slot, tower cluster and time.
 *
 * Rules:
 * - A finding joins an open group with the same SIM slot and the same cluster key when it comes
 *   at most [GroupingConfig.joinWindowNs] after the latest activity of that group. A late finding
 *   also joins when it comes at most that long before the first finding of the group. Otherwise it
 *   starts a new group. When more than one open group matches, the group with the latest
 *   activity wins, then the lowest ID.
 * - A group closes when no new signal came for [GroupingConfig.closeAfterNs]. "Now" is the later
 *   of the injected clock and the latest trusted finding time. Replay sets its clock to the time
 *   of each finding before it calls [accept].
 * - A finding time more than one join window after the clock is unknown time. Such a finding never
 *   moves "now", never joins a group and is never joined. It gets its own group, which closes at
 *   once with [CloseReason.UNKNOWN_TIME], and it is counted. So one bad time cannot close other
 *   groups early.
 * - Device-wide findings ([SimSlot.DEVICE]) and each SIM slot have separate groups.
 * - Unknown evidence never joins other evidence, so it cannot raise a verdict. A finding with an
 *   unknown cluster (no cell, a cell without a PLMN, [Finding.NO_CLUSTER]) joins only a group of
 *   the same SIM slot with an unknown cluster and the same signal key. Repeats of one signal key
 *   count once, so such a join never changes a verdict.
 * - The open groups and the findings per group are bounded. Every eviction, drop and replacement
 *   is counted. A full group first drops the oldest repeat of a key. When every key is distinct, a
 *   stronger new finding replaces the oldest finding of the lowest class.
 *
 * The same findings in the same order, with the same clock readings, give the same groups. Group
 * state lives in memory only: the incident manager stores each update, so a process restart
 * starts with no open groups. This class is safe to call from many threads. The cluster lookup
 * runs before the grouper takes its lock.
 */
public class IncidentGrouper(
    private val clusterer: TowerClusterer,
    private val clock: ElapsedClock,
    private val config: GroupingConfig = GroupingConfig(),
) {
    private class OpenGroup(val id: Long, val sim: SimSlot, val clusterKey: String?, first: Finding) {
        // Set only for an unknown cluster: such a group holds repeats of this one key.
        val soleSignalKey: String? = if (clusterKey == null) first.signalKey else null
        val findings: MutableList<Finding> = ArrayList<Finding>().apply { add(first) }
        var firstNs: Long = first.tsElapsedNs
        var lastNs: Long = first.tsElapsedNs
        var firstEpochMs: Long = first.tsEpochMs
        var lastEpochMs: Long = first.tsEpochMs
        var lastActivityNs: Long = first.tsElapsedNs
        var dropped: Int = 0
        var replaced: Int = 0

        /** Adds [finding] and returns true when the group keeps it in its list. */
        fun add(finding: Finding, cap: Int): Boolean {
            updateTimes(finding)
            if (findings.size < cap) {
                findings.add(finding)
                return true
            }
            val repeat = indexOfOldestRepeat()
            if (repeat >= 0) {
                // Keep the first finding of every key, and drop the oldest repeat instead.
                dropped = dropped.saturatingInc()
                findings.removeAt(repeat)
                findings.add(finding)
                return true
            }
            val weakest = indexOfWeakest()
            val weakestRank = findings.getOrNull(weakest)?.rank()
            if (weakestRank != null && finding.rank() > weakestRank) {
                // Every key is distinct: a stronger signal must not be lost to a weaker one.
                replaced = replaced.saturatingInc()
                findings.removeAt(weakest)
                findings.add(finding)
                return true
            }
            dropped = dropped.saturatingInc()
            return false
        }

        fun snapshot(reason: CloseReason?): FindingGroup = FindingGroup(
            id = id,
            sim = sim,
            clusterKey = clusterKey,
            findings = findings.toList(),
            firstNs = firstNs,
            lastNs = lastNs,
            firstEpochMs = firstEpochMs,
            lastEpochMs = lastEpochMs,
            lastActivityNs = lastActivityNs,
            droppedFindings = dropped,
            replacedFindings = replaced,
            closeReason = reason,
        )

        private fun updateTimes(finding: Finding) {
            val ts = finding.tsElapsedNs
            if (ts < firstNs) {
                firstNs = ts
                firstEpochMs = finding.tsEpochMs
            }
            if (ts >= lastNs) {
                lastNs = ts
                lastEpochMs = finding.tsEpochMs
            }
            if (ts > lastActivityNs) lastActivityNs = ts
        }

        private fun indexOfOldestRepeat(): Int {
            val seen = HashSet<String>()
            findings.forEachIndexed { index, f -> if (!seen.add(f.signalKey)) return index }
            return -1
        }

        /** Returns the index of the oldest finding with the lowest rank, or -1 when empty. */
        private fun indexOfWeakest(): Int {
            var best = -1
            var bestRank = Int.MAX_VALUE
            findings.forEachIndexed { index, f ->
                val rank = f.rank()
                if (rank < bestRank) {
                    best = index
                    bestRank = rank
                }
            }
            return best
        }
    }

    private val lock = Any()

    // Keyed and iterated in group ID order, so every choice is deterministic.
    private val open = LinkedHashMap<Long, OpenGroup>()
    private var nextId = 1L
    private var latestFindingNs = Long.MIN_VALUE
    private var groupsStarted = 0L
    private var closedIdle = 0L
    private var evicted = 0L
    private var droppedFindings = 0L
    private var replacedFindings = 0L
    private var unknownTimeFindings = 0L

    /** Places [finding] in a group and closes the groups that became idle. */
    public fun accept(finding: Finding): GroupingUpdate {
        // The cluster lookup can read fixes. It runs outside the grouper lock.
        val cluster = clusterFor(finding)
        return synchronized(lock) { acceptLocked(finding, cluster) }
    }

    /** Closes every group with no new signal for the close time and returns them in ID order. */
    public fun closeIdle(): List<FindingGroup> = synchronized(lock) { closeIdleLocked(nowNs(clock.elapsedNanos())) }

    /**
     * The time in milliseconds until the first open group becomes idle (at least 1), or null when no
     * group is open. A caller that waits for this time and then calls [closeIdle] needs no
     * periodic check.
     */
    public fun nextCloseInMs(): Long? = synchronized(lock) {
        val now = nowNs(clock.elapsedNanos())
        open.values
            .minOfOrNull { saturatingSub(saturatingAdd(it.lastActivityNs, config.closeAfterNs), now) }
            ?.let { (it / 1_000_000L).coerceAtLeast(1L) }
    }

    /** Returns snapshots of the open groups in ID order. */
    public fun openGroups(): List<FindingGroup> = synchronized(lock) { open.values.map { it.snapshot(null) } }

    /** Returns the current counters. */
    public fun stats(): GroupingStats = synchronized(lock) {
        GroupingStats(
            openGroups = open.size,
            groupsStarted = groupsStarted,
            closedIdle = closedIdle,
            evicted = evicted,
            droppedFindings = droppedFindings,
            replacedFindings = replacedFindings,
            unknownTimeFindings = unknownTimeFindings,
        )
    }

    private fun acceptLocked(finding: Finding, cluster: String?): GroupingUpdate {
        val clockNs = clock.elapsedNanos()
        val ts = finding.tsElapsedNs
        if (ts > saturatingAdd(clockNs, config.joinWindowNs)) return acceptUnknownTime(finding, cluster, clockNs)
        if (ts > latestFindingNs) latestFindingNs = ts
        val now = nowNs(clockNs)
        val closed = closeIdleLocked(now)
        val target = findTarget(finding, cluster)
        val group = target ?: startGroup(finding, cluster, closed)
        val droppedBefore = group.dropped
        val replacedBefore = group.replaced
        val kept = if (target == null) true else group.add(finding, config.maxFindingsPerGroup)
        droppedFindings += (group.dropped - droppedBefore).toLong()
        replacedFindings += (group.replaced - replacedBefore).toLong()
        val snapshot = if (saturatingSub(now, group.lastActivityNs) >= config.closeAfterNs) {
            // A late finding can start or join a group that is already idle: close it at once.
            open.remove(group.id)
            closedIdle++
            group.snapshot(CloseReason.IDLE).also { closed.add(it) }
        } else {
            group.snapshot(null)
        }
        return GroupingUpdate(snapshot, target == null, kept, closed.toList())
    }

    private fun acceptUnknownTime(finding: Finding, cluster: String?, clockNs: Long): GroupingUpdate {
        unknownTimeFindings++
        // Close the groups that are idle by the trusted "now"; the bad time moves nothing.
        val closed = closeIdleLocked(nowNs(clockNs))
        // Never added to the open set, so it never joins and is never joined or evicted.
        val group = OpenGroup(nextId, finding.sim, cluster, finding)
        nextId++
        groupsStarted++
        val snapshot = group.snapshot(CloseReason.UNKNOWN_TIME)
        closed.add(snapshot)
        return GroupingUpdate(snapshot, startedNewGroup = true, findingKept = true, closed = closed.toList())
    }

    private fun clusterFor(finding: Finding): String? =
        if (finding.clusterKey == Finding.NO_CLUSTER) null else clusterer.clusterOf(finding.cellKey)

    private fun nowNs(clockNs: Long): Long = maxOf(clockNs, latestFindingNs)

    private fun closeIdleLocked(now: Long): MutableList<FindingGroup> {
        val closed = ArrayList<FindingGroup>()
        val iterator = open.values.iterator()
        while (iterator.hasNext()) {
            val group = iterator.next()
            if (saturatingSub(now, group.lastActivityNs) >= config.closeAfterNs) {
                iterator.remove()
                closedIdle++
                closed.add(group.snapshot(CloseReason.IDLE))
            }
        }
        return closed
    }

    private fun findTarget(finding: Finding, cluster: String?): OpenGroup? {
        var best: OpenGroup? = null
        for (group in open.values) {
            if (group.sim != finding.sim) continue
            val sameCluster = if (cluster != null) {
                group.clusterKey == cluster
            } else {
                group.clusterKey == null && group.soleSignalKey == finding.signalKey
            }
            if (!sameCluster || !inWindow(group, finding.tsElapsedNs)) continue
            // Strictly later activity wins, so on a tie the lower ID (seen first) stays.
            if (best == null || group.lastActivityNs > best.lastActivityNs) best = group
        }
        return best
    }

    private fun inWindow(group: OpenGroup, ts: Long): Boolean =
        saturatingSub(ts, group.lastActivityNs) <= config.joinWindowNs &&
            saturatingSub(group.firstNs, ts) <= config.joinWindowNs

    private fun startGroup(finding: Finding, cluster: String?, closed: MutableList<FindingGroup>): OpenGroup {
        if (open.size >= config.maxOpenGroups) {
            val victim = open.values.minWithOrNull(compareBy<OpenGroup> { it.lastActivityNs }.thenBy { it.id })
            if (victim != null) {
                open.remove(victim.id)
                evicted++
                closed.add(victim.snapshot(CloseReason.EVICTED))
            }
        }
        val group = OpenGroup(nextId, finding.sim, cluster, finding)
        // 2^63 groups cannot occur in the life of a device, so the ID never wraps.
        nextId++
        open[group.id] = group
        groupsStarted++
        return group
    }
}

/**
 * The rank of a finding for the per-group limit: corroboration ranks lowest, then weak, medium
 * and strong.
 */
private fun Finding.rank(): Int = when (signalClass) {
    SignalClass.CORROBORATION -> 1
    SignalClass.WEAK -> 2
    SignalClass.MEDIUM -> 3
    SignalClass.STRONG -> 4
}

/** Returns [a] minus [b], held at [Long.MIN_VALUE] or [Long.MAX_VALUE] when it overflows. */
internal fun saturatingSub(a: Long, b: Long): Long {
    val result = a - b
    // The subtraction overflowed when a and b have different signs and result's sign differs from a.
    return if (((a xor b) and (a xor result)) < 0) {
        if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        result
    }
}

/** Returns [a] plus [b], held at [Long.MIN_VALUE] or [Long.MAX_VALUE] when it overflows. */
internal fun saturatingAdd(a: Long, b: Long): Long {
    val result = a + b
    // The addition overflowed when a and b have the same sign and result's sign differs from a.
    return if (((a xor result) and (b xor result)) < 0) {
        if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        result
    }
}

private fun Int.saturatingInc(): Int = if (this == Int.MAX_VALUE) this else this + 1
