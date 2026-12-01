package dev.nightjar.mast.enforcement.descriptor

import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel

/**
 * What the resolver knows about one SIM: the availability of each capability and the install
 * level.
 *
 * @property availability The availability of each capability for this SIM. A capability that the
 *   map does not hold counts as not provided.
 * @property installLevel The installed level, or null when it is not known.
 */
data class CapabilitySnapshot(
    val availability: Map<CapabilityId, Availability>,
    val installLevel: InstallLevel?,
)

/** Why an action is not available. */
enum class UnavailableKind {
    /** No descriptor has this action ID. */
    UNKNOWN_ACTION,

    /** The descriptor has status `design`: the action is not built. */
    DESIGN_ONLY,

    /** The capability state of the SIM could not be read. */
    STATE_UNKNOWN,

    /** The install level is not known yet. */
    INSTALL_LEVEL_UNKNOWN,

    /** The installed level is lower than the descriptor needs. */
    INSTALL_LEVEL_TOO_LOW,

    /** A required capability is not usable. */
    CAPABILITY_MISSING,

    /** The research result that proves an `investigate` action is not in the device profile. */
    NOT_PROVEN,
}

/**
 * Whether an action can run on one SIM now.
 */
sealed interface ActionAvailability {
    /**
     * Every check passed.
     *
     * @property degraded The required capabilities that work with reduced coverage or accuracy, in
     *   descriptor order.
     */
    data class Available(val degraded: List<CapabilityId>) : ActionAvailability

    /**
     * The action cannot run.
     *
     * @property kind Which check failed.
     * @property capability The capability that blocks the action, or null when the block is not a
     *   capability.
     * @property reasonKey The string resource key for the "not available on this phone" text.
     * @property requiredLevel The install level that would remove the block, or null when no level
     *   helps.
     */
    data class Unavailable(
        val kind: UnavailableKind,
        val capability: CapabilityId?,
        val reasonKey: String,
        val requiredLevel: InstallLevel?,
    ) : ActionAvailability
}

/**
 * Resolves the availability of an action for one SIM.
 *
 * The checks run in this order and the first one that fails gives the result:
 * 1. The status is not `design`.
 * 2. The install level is known and at least the descriptor's `min_install_level`.
 * 3. Each capability in `requires.all`, in descriptor order, is available or degraded.
 * 4. When `requires.any` is not empty, at least one of its capabilities is available or degraded.
 *    If none is, the first one in descriptor order blocks the action.
 * 5. For status `investigate`, the `proven_by` capability is available. Degraded does not count:
 *    a research result either proves the action or it does not.
 *
 * A capability that the snapshot does not hold counts as not provided. Unknown, unverified,
 * missing and unreadable states always give [ActionAvailability.Unavailable], never available.
 *
 * The reason keys are the capability reason keys of the registry, which has their English text.
 */
object ActionAvailabilityResolver {
    /** The reason key when no part of the app provides a capability. */
    const val REASON_NOT_PROVIDED: String = "cap_reason_not_provided"

    /** The reason key when the install level is not known yet. */
    const val REASON_INSTALL_LEVEL_UNKNOWN: String = "cap_reason_install_level_unknown"

    /** The reason key for an action that does not work on this phone. */
    const val REASON_UNAVAILABLE: String = "cap_reason_unavailable"

    /** The reason key for a definition that has an error or is missing. */
    const val REASON_INVALID: String = "cap_reason_invalid_feature"

    /** The reason key when a permission is missing. */
    const val REASON_NEEDS_PERMISSION: String = "cap_reason_needs_permission"

    /** Resolves [descriptor] against [snapshot]. */
    fun resolve(descriptor: ActionDescriptor, snapshot: CapabilitySnapshot): ActionAvailability {
        if (descriptor.problems().isNotEmpty()) return unknownAction()
        if (descriptor.status == FeatureStatus.DESIGN) {
            return ActionAvailability.Unavailable(UnavailableKind.DESIGN_ONLY, null, REASON_UNAVAILABLE, null)
        }
        val min = descriptor.minInstallLevel
        val level = snapshot.installLevel
        when {
            level == null -> return ActionAvailability.Unavailable(
                UnavailableKind.INSTALL_LEVEL_UNKNOWN,
                null,
                REASON_INSTALL_LEVEL_UNKNOWN,
                min,
            )
            level < min -> return ActionAvailability.Unavailable(
                UnavailableKind.INSTALL_LEVEL_TOO_LOW,
                null,
                CapabilityReasons.forMissingLevel(min),
                min,
            )
        }
        val requirement = descriptor.requirement
        val availability = snapshot.availability
        for (id in requirement.all) {
            if (!isUsable(availability[id])) return blockedBy(id, availability[id])
        }
        if (requirement.any.isNotEmpty() && requirement.any.none { isUsable(availability[it]) }) {
            val first = requirement.any.first()
            return blockedBy(first, availability[first])
        }
        if (descriptor.status == FeatureStatus.INVESTIGATE) {
            // problems() is empty, so proven_by is present and in the catalog.
            val proof = descriptor.provenByCapability ?: return unknownAction()
            val state = availability[proof]
            if (state?.status != AvailabilityStatus.AVAILABLE) {
                return ActionAvailability.Unavailable(
                    UnavailableKind.NOT_PROVEN,
                    proof,
                    CapabilityReasons.NOT_PROBED,
                    null,
                )
            }
        }
        val degraded = requirement.ids.filter { availability[it]?.status == AvailabilityStatus.DEGRADED }
        return ActionAvailability.Available(degraded)
    }

    /** The result for an action ID that has no valid descriptor. */
    fun unknownAction(): ActionAvailability.Unavailable =
        ActionAvailability.Unavailable(UnavailableKind.UNKNOWN_ACTION, null, REASON_INVALID, null)

    /** The result when the capability state of a SIM could not be read. */
    fun stateUnknown(): ActionAvailability.Unavailable =
        ActionAvailability.Unavailable(UnavailableKind.STATE_UNKNOWN, null, CapabilityReasons.NOT_PROBED, null)

    private fun isUsable(state: Availability?): Boolean =
        state != null && (state.status == AvailabilityStatus.AVAILABLE || state.status == AvailabilityStatus.DEGRADED)

    private fun blockedBy(id: CapabilityId, state: Availability?): ActionAvailability.Unavailable {
        if (state == null) {
            return ActionAvailability.Unavailable(UnavailableKind.CAPABILITY_MISSING, id, REASON_NOT_PROVIDED, null)
        }
        val key = state.reasonKey.ifBlank { defaultKey(state.status, state.requiredLevel) }
        return ActionAvailability.Unavailable(UnavailableKind.CAPABILITY_MISSING, id, key, state.requiredLevel)
    }

    private fun defaultKey(status: AvailabilityStatus, level: InstallLevel?): String = when (status) {
        AvailabilityStatus.NEEDS_INSTALL -> level?.let { CapabilityReasons.forMissingLevel(it) } ?: REASON_UNAVAILABLE
        AvailabilityStatus.NEEDS_PERMISSION -> REASON_NEEDS_PERMISSION
        AvailabilityStatus.UNVERIFIED -> CapabilityReasons.UNVERIFIED
        AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.AVAILABLE, AvailabilityStatus.DEGRADED -> REASON_UNAVAILABLE
    }
}
