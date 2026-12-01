package dev.nightjar.mast.backend.bridgeclient.health

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityDescriptor
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.Tier

/**
 * The capabilities that a bridge absence state makes unavailable, for the capability registry.
 *
 * - [BridgeAvailabilityState.NO_ROOT]: every capability that only the bridge can give (its typical
 *   tiers are all bridge tiers: T1, T2 or T3) and `sys.root` become UNAVAILABLE with the reason
 *   `no_root`. Framework and radio interface capabilities stay as they are.
 * - [BridgeAvailabilityState.NO_DIAG]: the capabilities that read the modem DIAG stream (decoded
 *   radio and network messages, raw DIAG capture, the DIAG log mask, the F3 message data) become
 *   UNAVAILABLE with the reason `no_diag`. QMI and EFS2 capabilities stay as probed.
 * - Every other state gives no change: the registry keeps its own probe results.
 *
 * Each change has [AvailabilityConfidence.PROBED], because the bridge state is a check on this
 * device, and no install level that would help.
 */
object DegradedCapabilities {

    private val BRIDGE_TIERS: Set<Tier> = setOf(Tier.T1, Tier.T2, Tier.T3)

    /** The root capability. */
    val ROOT: CapabilityId = CapabilityId("sys.root")

    /** The ID prefixes of the capabilities that read the DIAG stream. */
    val DIAG_PREFIXES: List<String> = listOf("obs.rrc.", "obs.nas.", "obs.sib.", "obs.meta.")

    /** The single capabilities that need the DIAG stream. */
    val DIAG_IDS: Set<CapabilityId> = setOf(
        CapabilityId("obs.raw.diag"),
        CapabilityId("obs.raw.qmdl_capture"),
        CapabilityId("ctl.diag.mask"),
        CapabilityId("data.f3_map"),
        CapabilityId("data.qdb.matched"),
    )

    /** True when [descriptor] needs the DIAG stream. */
    fun needsDiag(descriptor: CapabilityDescriptor): Boolean {
        val id = descriptor.id
        return id in DIAG_IDS || DIAG_PREFIXES.any { id.value.startsWith(it) }
    }

    /** True when only the bridge can give [descriptor]. */
    fun bridgeOnly(descriptor: CapabilityDescriptor): Boolean =
        descriptor.typicalTiers.isNotEmpty() && BRIDGE_TIERS.containsAll(descriptor.typicalTiers)

    /**
     * The availability changes that [availability] makes to the capabilities of [catalog]. An
     * empty map means "no change".
     */
    fun overrides(
        availability: BridgeAvailability,
        catalog: Collection<CapabilityDescriptor>,
    ): Map<CapabilityId, Availability> = when (availability.state) {
        BridgeAvailabilityState.NO_ROOT -> {
            val blocked = unavailable(BridgeAvailabilityReasons.NO_ROOT)
            catalog.filter { it.id == ROOT || bridgeOnly(it) }.associate { it.id to blocked }
        }
        BridgeAvailabilityState.NO_DIAG -> {
            val blocked = unavailable(BridgeAvailabilityReasons.NO_DIAG)
            catalog.filter { needsDiag(it) }.associate { it.id to blocked }
        }
        BridgeAvailabilityState.UNKNOWN,
        BridgeAvailabilityState.CONNECTING,
        BridgeAvailabilityState.UP,
        BridgeAvailabilityState.DOWN,
        BridgeAvailabilityState.REFUSED,
        BridgeAvailabilityState.STOPPED,
        -> emptyMap()
    }

    private fun unavailable(reason: String) = Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = reason,
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )
}
