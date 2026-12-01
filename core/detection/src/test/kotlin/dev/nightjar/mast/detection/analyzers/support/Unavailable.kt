package dev.nightjar.mast.detection.analyzers.support

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableReason
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import nightjar.contract.v1.Confidence

/**
 * Activation inputs in which every capability of [descriptor] (required, any-of and optional) is
 * available and probed, and [overrides] change the status of some of them.
 *
 * As in the app, an observation or vendor capability gives every event type that the descriptor
 * consumes, and any other capability kind gives none. Each consumed type is reachable at high
 * confidence while a usable capability gives it.
 */
internal fun activationInputs(
    descriptor: AnalyzerDescriptor,
    overrides: Map<String, AvailabilityStatus> = emptyMap(),
): ActivationInputs {
    val ids = (descriptor.requires.all + descriptor.requires.any + descriptor.optional).distinct()
    val capabilities = ids.associateWith { id -> availability(overrides[id.value] ?: AvailabilityStatus.AVAILABLE) }
    val provided = ids.associateWith { id ->
        if (id.givesEvents()) descriptor.consumes.toSet() else emptySet()
    }
    val reach = LinkedHashMap<String, Confidence>()
    for ((id, availability) in capabilities) {
        val usable = availability.status == AvailabilityStatus.AVAILABLE ||
            availability.status == AvailabilityStatus.DEGRADED
        if (!usable) continue
        provided[id].orEmpty().forEach { reach[it] = Confidence.CONFIDENCE_HIGH }
    }
    return ActivationInputs(capabilities = capabilities, reachableConfidence = reach, providedEventTypes = provided)
}

/** A probed availability with [status]. */
internal fun availability(status: AvailabilityStatus): Availability =
    Availability(status, "replay_test", null, AvailabilityConfidence.PROBED)

private fun CapabilityId.givesEvents(): Boolean = value.startsWith("obs.") || value.startsWith("vendor.")

/**
 * The reason that Device check shows for [descriptor] when a required capability has [status]:
 * the descriptor `unavailable` entry for that state, or null when the descriptor has none.
 */
internal fun unavailableReason(descriptor: AnalyzerDescriptor, status: AvailabilityStatus): UnavailableReason? =
    descriptor.unavailable.firstOrNull { it.state.status == status }

/** The string resource name of the reason. */
internal val UnavailableReason.resourceName: String
    get() = reason.key
