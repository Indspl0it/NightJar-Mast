package dev.nightjar.mast.dal.registry.resolve

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.MergedAvailability

/** Whether one feature can run on this phone now. */
sealed interface Resolution {
    /**
     * Every required capability is available or degraded, and the install level is met.
     *
     * @property degraded The required capabilities that work with reduced coverage or accuracy,
     *   in the order the descriptor names them.
     */
    data class Available(val degraded: List<CapabilityId>) : Resolution

    /**
     * The feature cannot run.
     *
     * @property capability The first capability that blocks the feature, or null when the install
     *   level or the descriptor itself blocks it.
     * @property status The status of the blocking capability, or the status that the block means.
     * @property reasonKey The string resource key for the "not available on this phone" text. It is
     *   always one of [ResolveReasons.all].
     * @property requiredLevel The install level that would remove the block, or null when no level helps.
     */
    data class Blocked(
        val capability: CapabilityId?,
        val status: AvailabilityStatus,
        val reasonKey: String,
        val requiredLevel: InstallLevel?,
    ) : Resolution
}

/**
 * Resolves feature descriptors against the merged capability map.
 *
 * The checks run in this order and the first one that fails gives the result:
 * 1. The descriptor has no problems (see [FeatureDescriptor.problems]).
 * 2. The install level is known and at least [FeatureDescriptor.minInstallLevel].
 * 3. Each capability in `requires.all`, in descriptor order, is available or degraded.
 * 4. When `requires.any` is not empty, at least one of its capabilities is available or degraded.
 *    If none is, the first one in descriptor order is the blocking capability.
 *
 * A capability that the map does not hold counts as unavailable, reason not provided. No input can
 * make an unknown or unverified capability count as available.
 */
object FeatureResolver {
    /** Resolves [feature] against [availability] with the installed level [installLevel] (null when unknown). */
    fun resolve(
        feature: FeatureDescriptor,
        availability: Map<CapabilityId, MergedAvailability>,
        installLevel: InstallLevel?,
    ): Resolution {
        if (feature.problems().isNotEmpty()) return invalidFeature()
        val min = feature.minInstallLevel
        when {
            installLevel == null -> return Resolution.Blocked(
                capability = null,
                status = AvailabilityStatus.UNVERIFIED,
                reasonKey = MergeReasons.INSTALL_LEVEL_UNKNOWN,
                requiredLevel = min,
            )

            installLevel < min -> return Resolution.Blocked(
                capability = null,
                status = AvailabilityStatus.NEEDS_INSTALL,
                reasonKey = CapabilityReasons.forMissingLevel(min),
                requiredLevel = min,
            )
        }
        val requires = feature.requires
        for (id in requires.all) {
            val merged = availability[id]
            if (merged == null || !merged.isUsable) return blockedBy(id, merged)
        }
        if (requires.any.isNotEmpty() && requires.any.none { availability[it]?.isUsable == true }) {
            val first = requires.any.first()
            return blockedBy(first, availability[first])
        }
        val degraded = requires.ids.filter { availability[it]?.status == AvailabilityStatus.DEGRADED }
        return Resolution.Available(degraded)
    }

    /** The result for a descriptor that has an error. */
    internal fun invalidFeature(): Resolution.Blocked = Resolution.Blocked(
        capability = null,
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = ResolveReasons.INVALID_FEATURE,
        requiredLevel = null,
    )

    private fun blockedBy(id: CapabilityId, merged: MergedAvailability?): Resolution.Blocked {
        if (merged == null) {
            return Resolution.Blocked(id, AvailabilityStatus.UNAVAILABLE, MergeReasons.NOT_PROVIDED, null)
        }
        val state = merged.availability
        return Resolution.Blocked(
            capability = id,
            status = state.status,
            reasonKey = ResolveReasons.displayable(state.reasonKey, state.status, state.requiredLevel),
            requiredLevel = state.requiredLevel,
        )
    }
}

/**
 * Feature resolution against the current state of a [CapabilityRegistry].
 *
 * The map and the install level are read one after the other, not as one snapshot. When an update
 * runs between the two reads, the result can mix two states for one call. The next call sees the
 * new state, and the map itself already applies the install level to every capability.
 */
class RegistryFeatureResolver(private val registry: CapabilityRegistry) {
    /** Resolves [feature] against the current map and install level. */
    fun resolve(feature: FeatureDescriptor): Resolution {
        val level = registry.inputs.install.level
        return FeatureResolver.resolve(feature, registry.availability.value, level)
    }

    /** The per-feature availability list for onboarding, Health and the compatibility matrix. */
    fun matrix(features: Collection<FeatureDescriptor>): FeatureMatrix {
        val level = registry.inputs.install.level
        return FeatureMatrix.build(features, registry.availability.value, level)
    }
}
