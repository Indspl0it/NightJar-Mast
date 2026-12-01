package dev.nightjar.mast.core.api.service.detection

import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The health of one pipeline component, as the component reports it.
 *
 * @property state The state of the component. [SourceState.UNKNOWN] when the component cannot
 *   tell.
 * @property reasonKey The string resource key that explains a state other than
 *   [SourceState.LIVE], or null.
 * @property lastDataMs The wall-clock time of the last data, in milliseconds since the epoch, or
 *   null when no data arrived yet.
 * @property eventsDropped The count of events that the component dropped since it started.
 * @since apiLevel 1
 */
public data class PipelineHealth(
    public val state: SourceState,
    public val reasonKey: String? = null,
    public val lastDataMs: Long? = null,
    public val eventsDropped: Long = 0,
) {
    init {
        require(state == SourceState.LIVE || !reasonKey.isNullOrBlank()) {
            "A component that is not live needs a reason key: $state"
        }
        require(lastDataMs == null || lastDataMs >= 0) { "A data time cannot be before the epoch: $lastDataMs" }
        require(eventsDropped >= 0) { "A drop count cannot be negative: $eventsDropped" }
    }
}

/**
 * Something NightJar cannot see now, shown to the user as an honest limit.
 *
 * @property component The component that cannot see, as it reported itself.
 * @property reasonKey The string resource key that explains what is not seen and why.
 * @property capability The capability that is missing, or null when no single capability is the
 *   cause.
 * @property sinceMs The wall-clock time when the blind spot started, in milliseconds since the
 *   epoch.
 * @since apiLevel 1
 */
public data class BlindSpot(
    public val component: String,
    public val reasonKey: String,
    public val capability: CapabilityId? = null,
    public val sinceMs: Long,
) {
    init {
        require(component.isNotBlank()) { "A blind spot needs a component." }
        require(reasonKey.isNotBlank()) { "A blind spot needs a reason key." }
        require(sinceMs >= 0) { "A blind spot cannot start before the epoch: $sinceMs" }
    }
}

/**
 * The registry of pipeline health. Each component (provider, analyzer runner, bridge client,
 * recorder) reports its own health here.
 *
 * It serves two rules: every screen states what NightJar cannot see, and a stopped data source
 * shows as a gap, never as a quiet "all clear".
 *
 * @since apiLevel 1
 */
public interface HealthRegistry {
    /**
     * Records [health] for [component]. A later report for the same component replaces the earlier
     * one. A component ID is non-blank and at most [MAX_COMPONENT_ID] characters; other IDs are
     * ignored. The registry keeps at most [MAX_COMPONENTS] components; reports for new components
     * beyond that are ignored and counted as dropped.
     */
    public fun report(component: String, health: PipelineHealth)

    /** The last health of each component, by component ID. */
    public val statuses: StateFlow<Map<String, PipelineHealth>>

    /**
     * The current blind spots, oldest first. A component that is not live, or that reported
     * nothing since start, adds a blind spot.
     */
    public val blindSpots: StateFlow<List<BlindSpot>>

    public companion object {
        /** The longest component ID. */
        public const val MAX_COMPONENT_ID: Int = 64

        /** The most components that the registry keeps. */
        public const val MAX_COMPONENTS: Int = 128
    }
}

/**
 * Why the recorder has no data for a time span.
 *
 * @since apiLevel 1
 */
public enum class GapReason {
    /** The app process was not running, for example after the system stopped it. */
    PROCESS_STOPPED,

    /** The modem restarted. */
    MODEM_RESTART,

    /** The root bridge was not connected. */
    BRIDGE_DOWN,

    /** The user stopped monitoring. */
    MONITORING_OFF,

    /** The recorder storage was full. */
    STORAGE_FULL,

    /** The recorder cannot tell why. */
    UNKNOWN,
}

/**
 * A span without monitoring data.
 *
 * @property span The wall-clock span without data.
 * @property reason Why there is no data.
 * @since apiLevel 1
 */
public data class MonitoringGap(
    public val span: TimeSpan,
    public val reason: GapReason,
)

/**
 * How much storage the recorder uses.
 *
 * @property usedBytes The bytes in use, pinned windows included.
 * @property pinnedBytes The bytes that pinned windows hold. They are kept when the ring rotates.
 * @property capBytes The storage cap. The recorder deletes the oldest unpinned data to stay below it.
 * @property oldestMs The wall-clock time of the oldest kept data, or null when the recorder is empty.
 * @since apiLevel 1
 */
public data class StorageUsage(
    public val usedBytes: Long,
    public val pinnedBytes: Long,
    public val capBytes: Long,
    public val oldestMs: Long? = null,
) {
    init {
        require(usedBytes >= 0) { "Used bytes cannot be negative: $usedBytes" }
        require(pinnedBytes in 0..usedBytes) { "Pinned bytes must be from 0 to the used bytes: $pinnedBytes" }
        require(capBytes > 0) { "The storage cap must be more than 0: $capBytes" }
        require(oldestMs == null || oldestMs >= 0) { "A data time cannot be before the epoch: $oldestMs" }
    }
}

/**
 * The result of [RecorderControl.pin].
 *
 * @since apiLevel 1
 */
public enum class PinResult {
    /** The window is now pinned. */
    PINNED,

    /** The window was already pinned in full. Nothing changed. */
    ALREADY_PINNED,

    /** The recorder holds no data in the window. Nothing changed. */
    NO_DATA,

    /** Pinned data would exceed the share of the cap that pins may use. Nothing changed. */
    PIN_QUOTA_FULL,

    /** The recorder could not write the pin, for example after an I/O error. Nothing changed. */
    FAILED,
}

/**
 * Control of the raw-event recorder (the rolling ring of modem and radio events).
 *
 * It serves the rule that raw evidence around an incident is kept for review and export, and that
 * every span without data is shown as a gap.
 *
 * @since apiLevel 1
 */
public interface RecorderControl {
    /**
     * Keeps the raw events in [window] when the ring rotates. Overlapping pins merge. The result
     * says precisely what happened; every result other than [PinResult.PINNED] leaves the state
     * unchanged.
     */
    public suspend fun pin(window: TimeSpan): PinResult

    /**
     * The monitoring gaps: first the known gaps of the kept data, oldest first, then each new gap
     * when it ends.
     */
    public fun gaps(): Flow<MonitoringGap>

    /** The current storage use, or null before the recorder opened its storage. */
    public val storageUsage: StateFlow<StorageUsage?>
}
