package dev.nightjar.mast.app.wiring.capability

import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.DegradedCapabilities
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityDescriptor
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityMerger
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe

/**
 * Puts the bridge absence states into the capability registry.
 *
 * Without root, every capability that only the bridge gives is unavailable. Without the modem DIAG
 * service, every capability that reads the DIAG stream is unavailable. [DegradedCapabilities]
 * names those capabilities.
 *
 * Each one gets a failed runtime probe named [PROBE_ID]. A failed runtime probe is stronger than
 * every provider claim in the merge, so a stale claim of a backend (for example from a probe before
 * root was taken away) never makes such a capability usable.
 *
 * Other runtime probes of the same capability are kept: when this class sets its probe over one, it
 * remembers the old one and puts it back when the absence state ends. A probe that another part of
 * the app set later, over the probe of this class, is never removed.
 *
 * All other states (unknown, connecting, up, down, refused, stopped) set no probe. Then the
 * capabilities depend only on what the backends and the probe report say.
 */
class BridgeHealthOverrides(
    private val registry: CapabilityRegistry,
    private val catalog: Collection<CapabilityDescriptor> = CapabilityCatalog.entries,
) {
    private val lock = Any()

    /** The capabilities that hold the probe of this class, each with the probe it replaced. */
    private val displaced = HashMap<CapabilityId, RuntimeProbe?>()

    private var skippedCount = 0

    /** The capabilities that hold the probe of this class now. */
    val overridden: Set<CapabilityId>
        get() = synchronized(lock) { displaced.keys.toSet() }

    /**
     * How many times a probe was not set because the registry held the most runtime probes. That
     * capability then keeps its other inputs. The Health screen can show the count.
     */
    val skipped: Int
        get() = synchronized(lock) { skippedCount }

    /** Applies [availability] to the registry in one update. */
    fun apply(availability: BridgeAvailability) {
        synchronized(lock) {
            val reason = reasonFor(availability.state)
            val wanted: Set<CapabilityId> =
                if (reason == null) emptySet() else DegradedCapabilities.overrides(availability, catalog).keys
            registry.update { inputs -> transform(inputs, wanted, reason) }
        }
    }

    /** Called by [CapabilityRegistry.update] exactly one time, under [lock]. */
    private fun transform(inputs: MergeInputs, wanted: Set<CapabilityId>, reason: String?): MergeInputs {
        val runtime = LinkedHashMap(inputs.runtime)

        // Release the capabilities that are no longer wanted.
        val held = displaced.entries.iterator()
        while (held.hasNext()) {
            val (id, before) = held.next()
            if (id in wanted) continue
            if (runtime[id]?.probeId == PROBE_ID) {
                if (before == null) runtime.remove(id) else runtime[id] = before
            }
            held.remove()
        }

        if (reason != null && wanted.isNotEmpty()) {
            val probe = RuntimeProbe(PROBE_ID, ProbeOutcome.Failed(reason))
            for (id in wanted.sortedBy { it.value }) {
                val current = runtime[id]
                if (current?.probeId != PROBE_ID) {
                    if (current == null && runtime.size >= CapabilityMerger.MAX_RUNTIME_PROBES) {
                        skippedCount = if (skippedCount == Int.MAX_VALUE) skippedCount else skippedCount + 1
                        continue
                    }
                    // A probe that another part set over this one is the newest one to put back.
                    displaced[id] = current
                } else if (id !in displaced) {
                    displaced[id] = null
                }
                runtime[id] = probe
            }
        }
        return inputs.copy(runtime = runtime)
    }

    companion object {
        /** The runtime probe name of the bridge absence states. */
        const val PROBE_ID: String = "bridge_health"

        /** Reason key: root is denied, absent or not known. Text in `strings_registry_reasons.xml`. */
        const val NO_ROOT_REASON: String = "cap_reason_no_root"

        /** Reason key: the bridge runs, but the modem has no DIAG service. Text in `strings_registry_reasons.xml`. */
        const val NO_DIAG_REASON: String = "cap_reason_no_diag"

        /** The reason key for [state], or null when the state makes no capability unavailable. */
        fun reasonFor(state: BridgeAvailabilityState): String? = when (state) {
            BridgeAvailabilityState.NO_ROOT -> NO_ROOT_REASON
            BridgeAvailabilityState.NO_DIAG -> NO_DIAG_REASON
            BridgeAvailabilityState.UNKNOWN,
            BridgeAvailabilityState.CONNECTING,
            BridgeAvailabilityState.UP,
            BridgeAvailabilityState.DOWN,
            BridgeAvailabilityState.REFUSED,
            BridgeAvailabilityState.STOPPED,
            -> null
        }
    }
}
