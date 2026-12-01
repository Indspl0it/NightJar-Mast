package dev.nightjar.mast.app.wiring.rootbinder

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityMerger
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierAppInventoryAction
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle

/**
 * Puts the binder methods that do not work (`RootBinderInvoker.unavailable`) into the capability
 * registry. Each capability whose method threw or is missing gets a failed runtime probe named
 * [PROBE_ID]. A failed runtime probe is stronger than every provider claim, so a feature that needs
 * the method is unavailable until a later call of the method works.
 *
 * Other runtime probes of the same capability are kept: when this class sets its probe over one, it
 * remembers the old one and puts it back when the method works again. A probe that another part of
 * the app set later, over the probe of this class, is never removed.
 */
class RootBinderCapabilityOverrides(private val registry: CapabilityRegistry) {
    private val lock = Any()

    /** The capabilities that hold the probe of this class, each with the probe it replaced. */
    private val displaced = HashMap<CapabilityId, RuntimeProbe?>()

    /** The capabilities that hold the probe of this class now. */
    val overridden: Set<CapabilityId>
        get() = synchronized(lock) { displaced.keys.toSet() }

    /** Applies the [unavailable] binder methods (method name to reason key) in one update. */
    fun apply(unavailable: Map<String, String>) {
        synchronized(lock) {
            val wanted = reasonsOf(unavailable)
            registry.update { inputs -> transform(inputs, wanted) }
        }
    }

    /** Called by [CapabilityRegistry.update] exactly one time, under [lock]. */
    private fun transform(inputs: MergeInputs, wanted: Map<CapabilityId, String>): MergeInputs {
        val runtime = LinkedHashMap(inputs.runtime)

        // Release the capabilities whose methods work again.
        val held = displaced.entries.iterator()
        while (held.hasNext()) {
            val (id, before) = held.next()
            if (id in wanted.keys) continue
            if (runtime[id]?.probeId == PROBE_ID) {
                if (before == null) runtime.remove(id) else runtime[id] = before
            }
            held.remove()
        }

        for (id in wanted.keys.sortedBy { it.value }) {
            val probe = RuntimeProbe(PROBE_ID, ProbeOutcome.Failed(wanted.getValue(id)))
            val current = runtime[id]
            if (current?.probeId != PROBE_ID) {
                if (current == null && runtime.size >= CapabilityMerger.MAX_RUNTIME_PROBES) continue
                displaced[id] = current
            } else if (id !in displaced) {
                displaced[id] = null
            }
            runtime[id] = probe
        }
        return inputs.copy(runtime = runtime)
    }

    companion object {
        /** The runtime probe name of the root binder results. */
        const val PROBE_ID: String = "root_binder"

        /**
         * Reason key: the app tried the binder method on this phone and it threw or was missing.
         * Text in `strings_registry_reasons.xml`.
         */
        const val REASON: String = "cap_reason_probe_failed"

        /**
         * Reason key: the binder method threw `UnsupportedOperationException`, so the modem of this
         * phone does not support the setting. Text in `strings_registry_reasons.xml`.
         */
        const val REASON_MODEM_UNSUPPORTED: String = "cap_reason_modem_unsupported"

        private val ALLOWED_TYPES = CapabilityId("ctl.net_type.allowed_types")

        /** The carrier privilege list: one privilege check per installed package. */
        val CARRIER_PRIVILEGES: CapabilityId = CarrierAppInventoryAction.PRIVILEGES

        private val TOGGLE_CAPABILITIES: Map<RootToggle, CapabilityId> = mapOf(
            RootToggle.NULL_CIPHER_AND_INTEGRITY to CapabilityId("ctl.cipher.require"),
            RootToggle.CELLULAR_IDENTIFIER_DISCLOSURE to CapabilityId("ctl.transparency.enable"),
            RootToggle.SECURITY_ALGORITHMS_UPDATED to CapabilityId("ctl.transparency.enable"),
            RootToggle.N1_MODE to CapabilityId("ctl.n1.mode"),
            RootToggle.IMS_VOLTE to CapabilityId("ctl.ims.volte"),
            RootToggle.IMS_WIFI_CALLING to CapabilityId("ctl.ims.vowifi"),
        )

        /** Binder method name to the capability that needs it. */
        val METHOD_CAPABILITIES: Map<String, CapabilityId> = buildMap {
            put("getAllowedNetworkTypesForReason", ALLOWED_TYPES)
            put("setAllowedNetworkTypesForReason", ALLOWED_TYPES)
            put(RootBinderRequest.CARRIER_PRIVILEGE_CHECK, CARRIER_PRIVILEGES)
            for ((toggle, id) in TOGGLE_CAPABILITIES) {
                (toggle.getters + toggle.setters).forEach { put(it, id) }
            }
        }

        /**
         * The reason key of each capability that [unavailable] (method name to reason key) names. A
         * capability gets [REASON_MODEM_UNSUPPORTED] only when every method of it that failed said
         * `modem_unsupported`; any other failure gives [REASON]. A method that no capability needs is ignored.
         */
        fun reasonsOf(unavailable: Map<String, String>): Map<CapabilityId, String> {
            val out = LinkedHashMap<CapabilityId, String>()
            for ((method, reason) in unavailable) {
                val id = METHOD_CAPABILITIES[method] ?: continue
                val key = if (reason == RootBinderReasons.MODEM_UNSUPPORTED) REASON_MODEM_UNSUPPORTED else REASON
                val before = out[id]
                out[id] = if (before == null || before == key) key else REASON
            }
            return out
        }

        /** The capabilities of [methods]. A method that no capability needs is ignored. */
        fun capabilitiesOf(methods: Collection<String>): Set<CapabilityId> =
            methods.mapNotNullTo(LinkedHashSet()) { METHOD_CAPABILITIES[it] }
    }
}
