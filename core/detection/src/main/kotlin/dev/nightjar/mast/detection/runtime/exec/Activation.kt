package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import nightjar.contract.v1.Confidence

/**
 * What activation reads. It names capabilities and event types only, never a backend or a vendor.
 *
 * @property capabilities the capability registry map: each known capability with its
 *   availability. A capability that is not in the map is not known.
 * @property reachableConfidence for each event type name (the descriptor `consumes` name), the
 *   best confidence that the current sources of that type can give. A type that is not in the
 *   map, or that maps to [Confidence.CONFIDENCE_UNSPECIFIED], has no known source.
 * @property providedEventTypes for each capability, the event type names that it provides. An
 *   empty set means the capability provides no events (for example a context capability). A
 *   capability that is not in the map provides events that are not known.
 * @property enabledOverrides the policy or user choice for an analyzer ID. An ID that is not in
 *   the map uses the descriptor `default_enabled`.
 */
data class ActivationInputs(
    val capabilities: Map<CapabilityId, Availability>,
    val reachableConfidence: Map<String, Confidence>,
    val providedEventTypes: Map<CapabilityId, Set<String>>,
    val enabledOverrides: Map<String, Boolean> = emptyMap(),
) {
    companion object {
        /** Nothing is known yet. No analyzer activates. */
        val NOTHING_KNOWN: ActivationInputs = ActivationInputs(emptyMap(), emptyMap(), emptyMap())
    }
}

/**
 * The context event type names: enforcement events, network type
 * changes, SIM changes, radio power changes, registration states and monitoring gaps. They tell
 * the state of the phone, of NightJar and of the monitoring, not a network message to judge, so
 * they reach every analyzer that consumes them whatever their confidence, also an unknown one.
 * The descriptor `min_confidence` filters only the other event types.
 */
val CONTEXT_EVENT_TYPES: Set<String> = setOf(
    EventTypeNames.nameOf(EventType.ENFORCEMENT_EVENT),
    EventTypeNames.nameOf(EventType.NET_TYPE_CHANGED),
    EventTypeNames.nameOf(EventType.SIM_CHANGED),
    EventTypeNames.nameOf(EventType.RADIO_POWER_CHANGED),
    EventTypeNames.nameOf(EventType.REGISTRATION_STATE),
    EventTypeNames.nameOf(EventType.MONITORING_GAP),
)

/** Why an analyzer does not run. */
enum class BlockReason {
    /** The analyzer is off: by default, by policy or by the user. */
    DISABLED,

    /** A required capability is not in the registry map. */
    CAPABILITY_UNKNOWN,

    /** A required capability is known but not available or degraded. */
    CAPABILITY_UNAVAILABLE,

    /** A consumed event type name is not an event type of this app version. */
    EVENT_TYPE_UNKNOWN,

    /** A required capability is usable, but the event types that it provides are not known. */
    PROVIDED_EVENTS_UNKNOWN,

    /** No source of a required event type is known. */
    SOURCE_UNKNOWN,

    /** The sources of a required event type cannot reach the descriptor `min_confidence`. */
    CONFIDENCE_TOO_LOW,
}

/**
 * One reason why an analyzer does not run.
 *
 * @property reason the reason.
 * @property subject the capability ID or event type name that the reason is about, or the
 *   analyzer ID for [BlockReason.DISABLED].
 */
data class Blocker(val reason: BlockReason, val subject: String)

/**
 * The activation of one analyzer.
 *
 * @property id the analyzer ID.
 * @property blockers every reason why the analyzer does not run, in check order. Empty when it
 *   runs.
 */
data class AnalyzerActivation(val id: String, val blockers: List<Blocker>) {
    /** True when the analyzer runs. */
    val active: Boolean
        get() = blockers.isEmpty()
}

/**
 * The activation of every analyzer, in ID order.
 *
 * @property analyzers one entry per analyzer ID.
 * @property duplicateIds analyzer IDs that came more than one time. The first one counts.
 */
data class ActivationReport(val analyzers: List<AnalyzerActivation>, val duplicateIds: List<String> = emptyList()) {
    /** The IDs of the analyzers that run. */
    val activeIds: Set<String> = analyzers.filter { it.active }.mapTo(LinkedHashSet()) { it.id }

    /** Returns the activation of [id], or null when no analyzer has that ID. */
    fun of(id: String): AnalyzerActivation? = analyzers.firstOrNull { it.id == id }

    companion object {
        val EMPTY: ActivationReport = ActivationReport(emptyList())
    }
}

/**
 * Decides which analyzers run.
 *
 * An analyzer runs only when all of these are true:
 * - It is enabled: the override for its ID, else the descriptor `default_enabled`.
 * - Every capability of `requires.all` is in the registry map with the status available or
 *   degraded.
 * - When `requires.any` is not empty, at least one of its capabilities is available or degraded.
 * - For every required event type, a source is known and its best confidence is at least the
 *   descriptor `min_confidence`. A required event type is a consumed type that a `requires.all`
 *   capability provides. Other consumed types are optional inputs: they never block, they only
 *   never arrive when their source is missing. The context event types
 *   ([CONTEXT_EVENT_TYPES]) are never checked: they reach the analyzer whatever their confidence.
 *
 * Unknown is never read as available: a capability that is not in the map blocks the analyzer
 * and is reported as unknown. A usable required capability whose provided event types are not
 * known blocks the analyzer too, and is reported. The planner reads capability IDs and event
 * type names only, so the same descriptor activates on every tier that provides them, with no
 * code change. It has no state and is safe to call from many threads.
 */
object ActivationPlanner {

    /** Returns the activation of each analyzer in [analyzers] for [inputs], in ID order. */
    fun evaluate(analyzers: List<CompiledAnalyzer>, inputs: ActivationInputs): ActivationReport {
        val seen = HashSet<String>()
        val duplicates = ArrayList<String>()
        val unique = ArrayList<CompiledAnalyzer>()
        for (analyzer in analyzers) {
            if (seen.add(analyzer.id)) unique += analyzer else duplicates += analyzer.id
        }
        val activations = unique.sortedBy { it.id }.map { AnalyzerActivation(it.id, blockersOf(it.descriptor, inputs)) }
        return ActivationReport(activations, duplicates.distinct().sorted())
    }

    /** Returns every reason why [descriptor] does not run with [inputs], in check order. */
    fun blockersOf(descriptor: AnalyzerDescriptor, inputs: ActivationInputs): List<Blocker> {
        val blockers = ArrayList<Blocker>()
        val enabled = inputs.enabledOverrides[descriptor.id] ?: descriptor.defaultEnabled
        if (!enabled) blockers += Blocker(BlockReason.DISABLED, descriptor.id)

        val consumed = descriptor.consumes.distinct()
        val consumedSet = consumed.toSet()
        // The consumed event types that a required capability provides. Only these must arrive.
        val required = HashSet<String>()
        for (id in descriptor.requires.all.sortedBy { it.value }) {
            val blocker = capabilityBlocker(id, inputs)
            if (blocker != null) {
                blockers += blocker
                continue
            }
            val provided = inputs.providedEventTypes[id]
            if (provided == null) {
                // Usable, but what it provides is not known: never read that as "nothing needed".
                blockers += Blocker(BlockReason.PROVIDED_EVENTS_UNKNOWN, id.value)
            } else {
                provided.filterTo(required) { it in consumedSet }
            }
        }
        val any = descriptor.requires.any.sortedBy { it.value }
        if (any.isNotEmpty()) {
            val anyBlockers = any.map { capabilityBlocker(it, inputs) }
            // One usable capability is enough. Otherwise every one of them is a reason.
            if (anyBlockers.all { it != null }) blockers += anyBlockers.filterNotNull()
        }

        val wanted = rank(descriptor.minConfidence)
        for (name in consumed) {
            if (EventTypeNames.typeOf(name) == null) {
                // A name this app does not know is a broken descriptor, not an optional input.
                blockers += Blocker(BlockReason.EVENT_TYPE_UNKNOWN, name)
                continue
            }
            // An optional input never blocks: when its source is missing, it never arrives.
            if (name !in required) continue
            // Context events reach the analyzer whatever their confidence, so they need no check.
            if (name in CONTEXT_EVENT_TYPES) continue
            val reach = inputs.reachableConfidence[name]
            if (reach == null || reach == Confidence.CONFIDENCE_UNSPECIFIED) {
                blockers += Blocker(BlockReason.SOURCE_UNKNOWN, name)
            } else if (rank(reach) < wanted) {
                blockers += Blocker(BlockReason.CONFIDENCE_TOO_LOW, name)
            }
        }
        return blockers
    }

    private fun capabilityBlocker(id: CapabilityId, inputs: ActivationInputs): Blocker? {
        val availability = inputs.capabilities[id] ?: return Blocker(BlockReason.CAPABILITY_UNKNOWN, id.value)
        return when (availability.status) {
            AvailabilityStatus.AVAILABLE, AvailabilityStatus.DEGRADED -> null
            AvailabilityStatus.UNAVAILABLE,
            AvailabilityStatus.NEEDS_INSTALL,
            AvailabilityStatus.NEEDS_PERMISSION,
            AvailabilityStatus.UNVERIFIED,
            -> Blocker(BlockReason.CAPABILITY_UNAVAILABLE, id.value)
        }
    }

    /** The rank of a descriptor `min_confidence`: high 3, medium 2, low 1. */
    internal fun rank(confidence: MinConfidence): Int = when (confidence) {
        MinConfidence.HIGH -> 3
        MinConfidence.MEDIUM -> 2
        MinConfidence.LOW -> 1
    }

    /** The rank of a known event confidence. [Confidence.CONFIDENCE_UNSPECIFIED] ranks below low. */
    internal fun rank(confidence: Confidence): Int = when (confidence) {
        Confidence.CONFIDENCE_HIGH -> 3
        Confidence.CONFIDENCE_MEDIUM -> 2
        Confidence.CONFIDENCE_LOW -> 1
        Confidence.CONFIDENCE_UNSPECIFIED -> 0
    }
}
