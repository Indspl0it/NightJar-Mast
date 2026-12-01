package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.IncidentId
import kotlinx.coroutines.flow.Flow

/**
 * Reads the detail of one check family for the Check screen: which detectors run, which cannot and
 * why, the incidents of the last 30 days and the protections that relate to the check.
 *
 * This interface only reads. Each function emits the current value first, then a new value each
 * time the detail changes.
 *
 * @since apiLevel 1
 */
public interface CheckDetailReader {

    /**
     * Emits the detail of one check family.
     *
     * @since apiLevel 1
     */
    public fun check(kind: CheckKind): Flow<CheckDetail>
}

/**
 * Where a detector gets its data.
 *
 * @since apiLevel 1
 */
public enum class DetectorSource {
    /** The modem logs. */
    MODEM_LOGS,

    /** The Android radio interface. */
    ANDROID_RADIO,

    /** The radio security events of Android. */
    SECURITY_EVENTS,

    /** The hook in the phone framework. */
    FRAMEWORK,
}

/**
 * The state of one detector. None of these states is a fault. A fault is a monitoring problem.
 *
 * @since apiLevel 1
 */
public enum class DetectorState {
    /** The detector runs. */
    RUNNING,

    /** The detector cannot run on this phone or with this access. [DetectorRow.unavailableReason] says why. */
    NOT_AVAILABLE,

    /** The user turned the detector off. */
    OFF,
}

/**
 * Why a detector cannot run. The screen states what would enable it.
 *
 * @since apiLevel 1
 */
public enum class UnavailableReason {
    /** The detector needs plaintext modem logs, and the logs on this phone are encrypted. */
    NEEDS_PLAINTEXT_MODEM_LOGS,

    /** The detector needs the LSPosed hook. */
    NEEDS_LSPOSED,

    /** The detector needs the boot module. */
    NEEDS_BOOT_MODULE,

    /** The phone does not expose the data. */
    NOT_ON_THIS_PHONE,
}

/**
 * One detector of a check family.
 *
 * @property detectorId The ID of the detector.
 * @property source Where the detector gets its data.
 * @property state The state of the detector.
 * @property unavailableReason Why the detector cannot run. Set only when [state] is
 *   [DetectorState.NOT_AVAILABLE].
 * @since apiLevel 1
 */
public data class DetectorRow(
    public val detectorId: String,
    public val source: DetectorSource,
    public val state: DetectorState,
    public val unavailableReason: UnavailableReason? = null,
) {
    init {
        require(detectorId.isNotBlank()) { "A detector needs an ID." }
        require((state == DetectorState.NOT_AVAILABLE) == (unavailableReason != null)) {
            "Only a detector that is not available has a reason."
        }
    }
}

/**
 * The mute of one check family.
 *
 * @property untilMs When the mute ends, in UTC epoch milliseconds, or null for a mute that lasts
 *   until the user unmutes.
 * @since apiLevel 1
 */
public data class CheckMute(
    public val untilMs: Long? = null,
) {
    init {
        require(untilMs == null || untilMs >= 0) { "A time cannot be negative: $untilMs" }
    }
}

/**
 * The detail of one check family.
 *
 * @property kind The check family.
 * @property state The state of the check now.
 * @property detectors The detectors of the family, each detector at most once.
 * @property incidents The incidents of the last 30 days that this family raised, newest first.
 * @property relatedFeatureIds The IDs of the shields that relate to the check, each at most once.
 * @property mute The mute of the family, or null when it is not muted.
 * @since apiLevel 1
 */
public data class CheckDetail(
    public val kind: CheckKind,
    public val state: CheckState,
    public val detectors: List<DetectorRow>,
    public val incidents: List<IncidentId> = emptyList(),
    public val relatedFeatureIds: List<String> = emptyList(),
    public val mute: CheckMute? = null,
) {
    init {
        require(detectors.map { it.detectorId }.toSet().size == detectors.size) { "Each detector appears once." }
        require(incidents.toSet().size == incidents.size) { "Each incident appears once." }
        require(relatedFeatureIds.toSet().size == relatedFeatureIds.size) { "Each feature appears once." }
        require(relatedFeatureIds.all { it.isNotBlank() }) { "A feature needs an ID." }
    }

    /**
     * The number of detectors that run.
     *
     * @since apiLevel 1
     */
    public val runningCount: Int
        get() = detectors.count { it.state == DetectorState.RUNNING }
}
