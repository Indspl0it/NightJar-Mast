package dev.nightjar.mast.core.api.service.detection

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import kotlinx.coroutines.flow.StateFlow

/**
 * The capability registry: what this phone can do now.
 *
 * It merges the capability catalog, the device profile, the backends that registered and the
 * probe results into one availability per capability. Analyzers, features and screens see only
 * capability IDs and availabilities, never backend or OEM types, so they work the same on
 * every phone.
 *
 * Unknown never reads as available: a capability that the registry does not know, or that no
 * probe has checked yet, never makes a feature [FeatureAvailability.Available].
 *
 * @since apiLevel 1
 */
public interface CapabilityRegistry {
    /**
     * The availability of every capability in the catalog. It serves the rule that each feature
     * shows whether it works on this phone and why not.
     */
    public val availability: StateFlow<Map<CapabilityId, Availability>>

    /**
     * The availability of [id], or null when the catalog has no such capability. The caller treats
     * null as "not available".
     */
    public fun availabilityOf(id: CapabilityId): Availability?

    /**
     * Resolves what a feature or analyzer needs against the current availability. It serves the
     * rule that a feature runs only when every capability it needs works, and that the user sees
     * the capability that blocks it.
     *
     * An ID that the catalog does not know blocks the requirement with
     * [FeatureAvailability.Unavailable]. Before the first merge the result is
     * [FeatureAvailability.Unknown].
     */
    public fun resolve(requirement: CapabilityRequirement): FeatureAvailability

    /**
     * The data-source tier that the last probe assigned, or null before the first probe. Null is
     * "unknown", never the best tier.
     */
    public val tier: StateFlow<Tier?>

    /**
     * The install levels that are present now (root with the bridge, the boot module, the LSPosed
     * module). Empty when none is present or before the first check.
     */
    public val installLevels: StateFlow<Set<InstallLevel>>

    /**
     * The plug-ins that the registry refused, for example for an unknown API level or a wrong
     * signature. It serves the rule that a refused plug-in is shown to the user, never silently
     * ignored. The list holds at most [MAX_REFUSED_PLUGINS] entries, newest last.
     */
    public val refusedPlugins: StateFlow<List<RefusedPlugin>>

    /**
     * The device profile that matched this phone, or null when no profile matched. Without a
     * profile, the OEM extensions stay off.
     */
    public val profile: StateFlow<DeviceProfileView?>

    public companion object {
        /** The most refused plug-ins that [refusedPlugins] keeps. */
        public const val MAX_REFUSED_PLUGINS: Int = 32
    }
}

/**
 * The result of resolving a [CapabilityRequirement].
 *
 * @since apiLevel 1
 */
public sealed interface FeatureAvailability {
    /**
     * Every needed capability works.
     *
     * @property degraded The needed capabilities that work with reduced coverage or accuracy.
     *   Empty when all work fully.
     */
    public data class Available(public val degraded: Set<CapabilityId> = emptySet()) : FeatureAvailability

    /**
     * At least one needed capability does not work.
     *
     * @property blockedBy The first capability that blocks the requirement, or null when the
     *   requirement itself is not valid (for example an empty "any" group after filtering).
     * @property status The status of [blockedBy]. Never [AvailabilityStatus.AVAILABLE] or
     *   [AvailabilityStatus.DEGRADED].
     * @property reasonKey The string resource key that explains why.
     * @property requiredLevel The install level that would make it work, or null when no level
     *   change helps.
     */
    public data class Unavailable(
        public val blockedBy: CapabilityId?,
        public val status: AvailabilityStatus,
        public val reasonKey: String,
        public val requiredLevel: InstallLevel?,
    ) : FeatureAvailability {
        init {
            require(status != AvailabilityStatus.AVAILABLE && status != AvailabilityStatus.DEGRADED) {
                "An unavailable feature cannot have the status $status."
            }
            require(reasonKey.isNotBlank()) { "An unavailable feature needs a reason key." }
        }
    }

    /** The registry has not merged its inputs yet. The caller treats it as "not available". */
    public data object Unknown : FeatureAvailability
}

/**
 * A plug-in that the registry refused.
 *
 * @property pluginId The ID that the plug-in declared. At most [MAX_ID_LENGTH] characters.
 * @property reasonKey The string resource key that explains the refusal.
 * @property atMs The wall-clock time of the refusal, in milliseconds since the epoch.
 * @since apiLevel 1
 */
public data class RefusedPlugin(
    public val pluginId: String,
    public val reasonKey: String,
    public val atMs: Long,
) {
    init {
        require(pluginId.isNotBlank()) { "A refused plug-in needs an ID." }
        require(pluginId.length <= MAX_ID_LENGTH) { "A plug-in ID has at most $MAX_ID_LENGTH characters." }
        require(reasonKey.isNotBlank()) { "A refused plug-in needs a reason key." }
        require(atMs >= 0) { "A refusal time cannot be before the epoch: $atMs" }
    }

    public companion object {
        /** The longest plug-in ID kept. A registry cuts a longer ID to this length. */
        public const val MAX_ID_LENGTH: Int = 128
    }
}

/**
 * The capability probe: it checks on this phone which data sources work and assigns the tier.
 *
 * It serves the rule that NightJar states what it can see on this phone and what it cannot.
 *
 * @since apiLevel 1
 */
public interface ProbeService {
    /**
     * Runs the probe and returns its outcome. Only one probe runs at a time: a call while a probe
     * runs waits for that probe and returns its outcome. Cancelling the caller cancels the wait,
     * not the probe. Probes only read; they never write to the modem.
     */
    public suspend fun runProbe(): ProbeOutcome

    /** The outcome of the last finished probe, or null when no probe has finished. */
    public val lastProbe: StateFlow<ProbeOutcome?>
}

/**
 * The result of one check inside a probe.
 *
 * @since apiLevel 1
 */
public enum class ProbeCheckResult {
    /** The source works. */
    PASSED,

    /** The source works with reduced coverage or accuracy. */
    DEGRADED,

    /** The source does not work. */
    FAILED,

    /** The check could not decide, for example after a timeout. Treated as "not working". */
    INCONCLUSIVE,
}

/**
 * One check of a probe.
 *
 * @property checkId The check ID, for example `diag_port_open`.
 * @property result The result.
 * @property reasonKey The string resource key that explains a result other than
 *   [ProbeCheckResult.PASSED], or null for a pass.
 * @since apiLevel 1
 */
public data class ProbeCheck(
    public val checkId: String,
    public val result: ProbeCheckResult,
    public val reasonKey: String? = null,
) {
    init {
        require(checkId.isNotBlank()) { "A probe check needs an ID." }
        require(result == ProbeCheckResult.PASSED || !reasonKey.isNullOrBlank()) {
            "A probe check that did not pass needs a reason key: $checkId"
        }
    }
}

/**
 * The outcome of one probe run.
 *
 * @property complete False when the probe stopped early (timeout, bridge lost, cancelled). The
 *   [tier] of an incomplete probe is the tier that the finished checks prove, never higher.
 * @property tier The tier that the probe assigned, or null when the checks cannot assign one.
 * @property installLevels The install levels that the probe found.
 * @property checks The checks, in run order. Check IDs are unique.
 * @property startedMs The wall-clock start time, in milliseconds since the epoch.
 * @property finishedMs The wall-clock end time. Not before [startedMs].
 * @since apiLevel 1
 */
public data class ProbeOutcome(
    public val complete: Boolean,
    public val tier: Tier?,
    public val installLevels: Set<InstallLevel>,
    public val checks: List<ProbeCheck>,
    public val startedMs: Long,
    public val finishedMs: Long,
) {
    init {
        require(startedMs >= 0) { "A probe cannot start before the epoch: $startedMs" }
        require(finishedMs >= startedMs) { "A probe cannot end ($finishedMs) before it starts ($startedMs)." }
        require(checks.map { it.checkId }.toSet().size == checks.size) { "Probe check IDs must be unique." }
    }

    /** The check with [checkId], or null when the probe did not run it. */
    public fun check(checkId: String): ProbeCheck? = checks.firstOrNull { it.checkId == checkId }
}
