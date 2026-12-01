package dev.nightjar.mast.replay.pipeline.detection

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import nightjar.contract.v1.Confidence

/**
 * Turns the capability registry map into the inputs of analyzer activation.
 *
 * The capability catalog does not say which event types each capability gives, or with which
 * confidence. Until it does, this class takes both from the loaded descriptors and the registry:
 *
 * - Event types: an observation or vendor capability gives each event type that a descriptor
 *   consumes while it names that capability in its required, any-of or optional list. Every
 *   other capability kind (system, control, context, data, future) gives no events. A capability
 *   that no descriptor names gives no events too, which no analyzer then waits for.
 *   This can only add event types to a capability, so activation asks for more sources, never
 *   fewer: it never reads a missing source as "not needed".
 * - Confidence of an event type: the best confidence of the usable capabilities that give it. A
 *   capability that a probe confirmed gives high, one that a backend declares gives medium, and
 *   one the registry inferred gives low. A degraded capability gives one step less. An event type
 *   that no usable capability gives has no entry, which reads as "no known source".
 *
 * Policy and user choices for analyzers are not wired yet, so each analyzer keeps its default
 * on or off state.
 *
 * Pure and thread-safe.
 */
class ActivationInputsAssembler(descriptors: Collection<AnalyzerDescriptor>) {

    /** The event types that each event-giving capability gives. */
    val providedEventTypes: Map<CapabilityId, Set<String>> = buildProvided(descriptors)

    /** The activation inputs for the registry map [capabilities]. */
    fun inputs(capabilities: Map<CapabilityId, Availability>): ActivationInputs {
        val reach = LinkedHashMap<String, Confidence>()
        for ((id, availability) in capabilities) {
            val confidence = confidenceOf(availability) ?: continue
            val types = providedEventTypes[id] ?: continue
            for (type in types) {
                val before = reach[type]
                if (before == null || rank(confidence) > rank(before)) reach[type] = confidence
            }
        }
        val provided = LinkedHashMap<CapabilityId, Set<String>>()
        for (id in capabilities.keys) provided[id] = providedEventTypes[id] ?: emptySet()
        return ActivationInputs(
            capabilities = capabilities,
            reachableConfidence = reach,
            providedEventTypes = provided,
        )
    }

    private companion object {
        val EVENT_KINDS: Set<CapabilityKind> = setOf(CapabilityKind.OBS, CapabilityKind.OEM)

        fun buildProvided(descriptors: Collection<AnalyzerDescriptor>): Map<CapabilityId, Set<String>> {
            val out = LinkedHashMap<CapabilityId, MutableSet<String>>()
            for (descriptor in descriptors.sortedBy { it.id }) {
                val named = descriptor.requires.all + descriptor.requires.any + descriptor.optional
                for (id in named) {
                    if (kindOf(id) !in EVENT_KINDS) continue
                    out.getOrPut(id) { LinkedHashSet() } += descriptor.consumes
                }
            }
            return out.mapValues { it.value.toSet() }
        }

        fun kindOf(id: CapabilityId): CapabilityKind? = try {
            id.kind
        } catch (_: IllegalArgumentException) {
            null
        }

        fun confidenceOf(availability: Availability): Confidence? {
            val base = when (availability.confidence) {
                AvailabilityConfidence.PROBED -> Confidence.CONFIDENCE_HIGH
                AvailabilityConfidence.DECLARED -> Confidence.CONFIDENCE_MEDIUM
                AvailabilityConfidence.INFERRED -> Confidence.CONFIDENCE_LOW
            }
            return when (availability.status) {
                AvailabilityStatus.AVAILABLE -> base
                AvailabilityStatus.DEGRADED -> lower(base)
                AvailabilityStatus.UNAVAILABLE,
                AvailabilityStatus.NEEDS_INSTALL,
                AvailabilityStatus.NEEDS_PERMISSION,
                AvailabilityStatus.UNVERIFIED,
                -> null
            }
        }

        fun lower(confidence: Confidence): Confidence = when (confidence) {
            Confidence.CONFIDENCE_HIGH -> Confidence.CONFIDENCE_MEDIUM
            else -> Confidence.CONFIDENCE_LOW
        }

        fun rank(confidence: Confidence): Int = when (confidence) {
            Confidence.CONFIDENCE_HIGH -> 3
            Confidence.CONFIDENCE_MEDIUM -> 2
            Confidence.CONFIDENCE_LOW -> 1
            Confidence.CONFIDENCE_UNSPECIFIED -> 0
        }
    }
}
