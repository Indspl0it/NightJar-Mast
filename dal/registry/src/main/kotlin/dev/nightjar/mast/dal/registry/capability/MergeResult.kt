package dev.nightjar.mast.dal.registry.capability

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId

/**
 * The merged availability of one capability.
 *
 * The frozen [AvailabilityStatus] names map to the registry terms as follows: "needs level L2 or L3"
 * is [AvailabilityStatus.NEEDS_INSTALL] with [Availability.requiredLevel] set, and "unknown" is
 * [AvailabilityStatus.UNVERIFIED].
 *
 * @property availability The status, reason key, required level and confidence.
 * @property providedBy The plug-in or runtime probe that supplies the capability. It is set only
 *   when the status is [AvailabilityStatus.AVAILABLE] or [AvailabilityStatus.DEGRADED].
 * @property fallbacks Other plug-ins or probes that can also supply the capability, best first.
 *   Empty when [providedBy] is null.
 * @property decidedBy The input that set the final status.
 */
data class MergedAvailability(
    val availability: Availability,
    val providedBy: String?,
    val fallbacks: List<String>,
    val decidedBy: DecisionSource,
) {
    /** The status of [availability]. */
    val status: AvailabilityStatus
        get() = availability.status

    /** True when features may use the capability: the status is available or degraded. */
    val isUsable: Boolean
        get() = status.isUsable()
}

/** The kind of input that took part in a merge decision. */
enum class DecisionSource {
    /** The catalog default: not provided, or a future standard. */
    CATALOG,

    /** A device backend. */
    BACKEND,

    /** An OEM extension. */
    OEM_EXTENSION,

    /** A runtime probe on this phone. */
    RUNTIME_PROBE,

    /** A status that the device profile declares. */
    PROFILE,

    /** The installed level is lower than the level the capability needs, or it is not known. */
    INSTALL_LEVEL,

    /** The phone-process hook of the LSPosed module is not loaded. */
    LSPOSED_HOOK,
}

/** What one input did in a merge decision. */
enum class StepOutcome {
    /** The input set the status. */
    DECIDED,

    /** The input made the status more restrictive. */
    RESTRICTED,

    /** The input can also supply the capability and is kept as a fallback. */
    FALLBACK,

    /** A stronger input replaced what this input said. */
    OVERRIDDEN,

    /** The input agreed with the status or was less restrictive, so it changed nothing. */
    NO_EFFECT,
}

/**
 * One input in the decision for one capability.
 *
 * @property source The kind of input.
 * @property sourceId The plug-in name, probe name, profile name, or null for
 *   the catalog and the install state.
 * @property status The status that the input says.
 * @property reasonKey The reason key that the input gives.
 * @property outcome What the input did.
 */
data class DecisionStep(
    val source: DecisionSource,
    val sourceId: String?,
    val status: AvailabilityStatus,
    val reasonKey: String,
    val outcome: StepOutcome,
)

/**
 * A plug-in that the registry refused because its API range does not contain the core API level.
 *
 * @property id The plug-in name.
 * @property version The plug-in version.
 * @property range The core API levels that the plug-in supports.
 * @property coreApiLevel The core API level of this build.
 */
data class PluginRejected(val id: String, val version: Int, val range: IntRange, val coreApiLevel: Int)

/** Why the merge ignored an input. */
enum class IgnoreCause {
    /** Another plug-in with the same name and a higher version, or the same version, came first. */
    DUPLICATE_PLUGIN,

    /** The plug-in does not apply to this phone. */
    PROVIDER_INACTIVE,

    /** The plug-in or probe name is empty, too long or has control characters. */
    INVALID_NAME,

    /** The capability is not in the catalog and is not an OEM capability of an accepted plug-in. */
    UNKNOWN_CAPABILITY,

    /** The plug-in claims a capability that its registration data does not list. */
    NOT_IN_PROVIDES,

    /** The input is above the limit for its kind. */
    OVER_LIMIT,
}

/**
 * One ignored input.
 *
 * @property sourceId The plug-in, probe or profile name.
 * @property capability The capability text, or null when the whole source is ignored.
 * @property cause Why the merge ignored it.
 */
data class IgnoredInput(val sourceId: String, val capability: String?, val cause: IgnoreCause)

/**
 * The trace of one merge, for the Health screen.
 *
 * @property decisions The decision steps per capability, in the same order as the merged map.
 * @property rejectedPlugins The refused plug-ins, at most [CapabilityMerger.MAX_RECORDED] of them.
 * @property ignoredInputs The ignored inputs, at most [CapabilityMerger.MAX_RECORDED] of them.
 * @property droppedCount The number of refused plug-ins and ignored inputs that the two lists do not show.
 */
data class MergeReport(
    val decisions: Map<CapabilityId, List<DecisionStep>>,
    val rejectedPlugins: List<PluginRejected>,
    val ignoredInputs: List<IgnoredInput>,
    val droppedCount: Int,
) {
    companion object {
        /** A report with no decisions. */
        val EMPTY: MergeReport = MergeReport(emptyMap(), emptyList(), emptyList(), 0)
    }
}

/**
 * The result of one merge.
 *
 * @property availability Exactly one entry per catalog capability, in catalog order, then one per
 *   accepted OEM capability that the catalog does not list, sorted by ID.
 * @property report The decision trace.
 */
data class MergeResult(val availability: Map<CapabilityId, MergedAvailability>, val report: MergeReport)

/** True for the statuses that features may use: available and degraded. */
fun AvailabilityStatus.isUsable(): Boolean = this == AvailabilityStatus.AVAILABLE || this == AvailabilityStatus.DEGRADED
