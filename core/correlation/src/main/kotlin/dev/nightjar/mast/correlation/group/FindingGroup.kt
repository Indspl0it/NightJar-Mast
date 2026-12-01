package dev.nightjar.mast.correlation.group

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * Gives the current time in nanoseconds of elapsed real time since boot.
 *
 * Production gives the system elapsed real time. Replay and tests give the recorded time, so the
 * same input always closes the same groups.
 */
public fun interface ElapsedClock {
    public fun elapsedNanos(): Long
}

/** Why a group closed. */
public enum class CloseReason {
    /** No new signal came for the close time. */
    IDLE,

    /** The open-group limit was reached and this group had the oldest activity. */
    EVICTED,

    /**
     * The finding time was more than one join window after the clock, so the time is not known.
     * The group holds only that finding and closes at once.
     */
    UNKNOWN_TIME,
}

/**
 * Limits and windows for [IncidentGrouper].
 *
 * @property joinWindowNs a signal joins an open group when it comes at most this long after the
 *   latest signal of the group. The edge is inclusive.
 * @property closeAfterNs a group closes when no new signal came for at least this long.
 * @property maxOpenGroups the most open groups. A new group above it evicts the open group with
 *   the oldest activity.
 * @property maxFindingsPerGroup the most findings that one group keeps.
 */
public data class GroupingConfig(
    public val joinWindowNs: Long = DEFAULT_JOIN_WINDOW_NS,
    public val closeAfterNs: Long = DEFAULT_CLOSE_AFTER_NS,
    public val maxOpenGroups: Int = DEFAULT_MAX_OPEN_GROUPS,
    public val maxFindingsPerGroup: Int = DEFAULT_MAX_FINDINGS_PER_GROUP,
) {
    init {
        require(joinWindowNs > 0) { "The join window must be positive: $joinWindowNs" }
        require(closeAfterNs >= joinWindowNs) {
            "A group must stay open at least as long as the join window: $closeAfterNs < $joinWindowNs"
        }
        require(maxOpenGroups >= 1) { "At least one open group must fit: $maxOpenGroups" }
        require(maxFindingsPerGroup >= 1) { "At least one finding per group must fit: $maxFindingsPerGroup" }
    }

    public companion object {
        public const val NANOS_PER_MINUTE: Long = 60_000_000_000L
        public const val DEFAULT_JOIN_WINDOW_NS: Long = 10 * NANOS_PER_MINUTE
        public const val DEFAULT_CLOSE_AFTER_NS: Long = 15 * NANOS_PER_MINUTE
        public const val DEFAULT_MAX_OPEN_GROUPS: Int = 64
        public const val DEFAULT_MAX_FINDINGS_PER_GROUP: Int = 256
    }
}

/**
 * A snapshot of one group of findings: the raw material of one incident.
 *
 * @property id the group ID. IDs start at 1 and grow by one for each new group.
 * @property sim the SIM slot of every finding in the group, or [SimSlot.DEVICE].
 * @property clusterKey the tower cluster key, or null when the cluster is not known. A group with
 *   an unknown cluster holds repeats of one signal key only.
 * @property findings the kept findings, in arrival order.
 * @property firstNs the earliest finding time, in nanoseconds of elapsed real time.
 * @property lastNs the latest finding time, on the same clock.
 * @property firstEpochMs the wall-clock time of the finding at [firstNs].
 * @property lastEpochMs the wall-clock time of the finding at [lastNs].
 * @property lastActivityNs the time that the join window and the close time count from: the
 *   latest finding.
 * @property droppedFindings the findings that the per-group limit removed or did not keep.
 * @property replacedFindings the findings of a lower class that a stronger new finding replaced
 *   when the group was full of distinct keys.
 * @property closeReason why the group closed, or null while it is open.
 */
public data class FindingGroup(
    public val id: Long,
    public val sim: SimSlot,
    public val clusterKey: String?,
    public val findings: List<Finding>,
    public val firstNs: Long,
    public val lastNs: Long,
    public val firstEpochMs: Long,
    public val lastEpochMs: Long,
    public val lastActivityNs: Long,
    public val droppedFindings: Int,
    public val replacedFindings: Int,
    public val closeReason: CloseReason?,
) {
    /** True while new findings can join this group. */
    public val open: Boolean
        get() = closeReason == null

    /** The distinct signal keys of the kept findings, in sorted order. */
    public val signalKeys: Set<String>
        get() = findings.map { it.signalKey }.toSortedSet()
}

/**
 * The result of one [IncidentGrouper.accept] call.
 *
 * @property group the group that took the finding, after the finding.
 * @property startedNewGroup true when the finding started [group].
 * @property findingKept false when the per-group limit did not keep the finding. The group times
 *   still include it.
 * @property closed the groups that closed in this step, [group] included when it closed at once.
 */
public data class GroupingUpdate(
    public val group: FindingGroup,
    public val startedNewGroup: Boolean,
    public val findingKept: Boolean,
    public val closed: List<FindingGroup>,
)

/**
 * Counters of [IncidentGrouper].
 *
 * @property openGroups the open groups now.
 * @property groupsStarted all groups started.
 * @property closedIdle the groups closed because no new signal came.
 * @property evicted the groups closed because the open-group limit was reached.
 * @property droppedFindings the findings that the per-group limit removed or did not keep.
 * @property replacedFindings the lower-class findings that a stronger new finding replaced.
 * @property unknownTimeFindings the findings with a time more than one join window after the
 *   clock. Each got its own group, closed at once.
 */
public data class GroupingStats(
    public val openGroups: Int,
    public val groupsStarted: Long,
    public val closedIdle: Long,
    public val evicted: Long,
    public val droppedFindings: Long,
    public val replacedFindings: Long,
    public val unknownTimeFindings: Long,
)
