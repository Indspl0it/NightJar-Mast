package dev.nightjar.mast.app.wiring.detectioninputs

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.store.api.StoreHealth

/**
 * The context and data capabilities that app parts serve, and how each one is decided.
 *
 * The detectors read these inputs as events on the bus (enforcement events of the journal,
 * network type changes that NightJar caused) or as context
 * that the context stage adds (learned 2G presence). A capability is available when the app part
 * behind it works now, so a detector that needs it can start.
 */
internal object ContextClaims {
    /** The enforcement journal: its enforcement events reach the bus. */
    val JOURNAL: CapabilityId = CapabilityId("ctx.journal")

    /** Network type changes that NightJar caused are marked, so detectors can leave them out. */
    val OWN_NET_TYPE_CHANGE: CapabilityId = CapabilityId("ctx.enforcement.own_net_type_change")

    /** The learned 2G presence per network and place. */
    val TWO_G_LEARNED: CapabilityId = CapabilityId("ctx.two_g_learned")

    /** Two SIMs are active at the same time. */
    val DUAL_SIM: CapabilityId = CapabilityId("ctx.sim.dual_active")

    /** The cell history in the store. */
    val CELL_HISTORY: CapabilityId = CapabilityId("data.cell_history")

    /** The country table of the identity checks, bundled with the app. */
    val COUNTRY_PROFILE: CapabilityId = CapabilityId("data.country_profile")

    /** The familiar Wi-Fi networks in the store. */
    val TRUSTED_WIFI: CapabilityId = CapabilityId("data.trusted_wifi")

    /**
     * A capability that the store serves: available while the database is open, degraded while
     * it recovers (reads can fail), unavailable when it is corrupt.
     */
    fun storeBacked(id: CapabilityId, state: StoreHealth.State): Availability = when (state) {
        StoreHealth.State.OPEN -> probed(id, AvailabilityStatus.AVAILABLE)
        StoreHealth.State.RECOVERING -> probed(id, AvailabilityStatus.DEGRADED)
        StoreHealth.State.CORRUPT -> probed(id, AvailabilityStatus.UNAVAILABLE)
    }

    /**
     * The learned 2G presence needs the store and an own position for the place key. With
     * location use off the learner knows no place, so the capability is degraded.
     */
    fun twoGLearned(state: StoreHealth.State, locationUseOn: Boolean): Availability {
        val store = storeBacked(TWO_G_LEARNED, state)
        return if (store.status == AvailabilityStatus.AVAILABLE && !locationUseOn) {
            probed(TWO_G_LEARNED, AvailabilityStatus.DEGRADED)
        } else {
            store
        }
    }

    /**
     * Two active SIMs from the number of active subscriptions. Null means the count cannot be read
     * because the phone permission is missing.
     */
    fun dualSim(activeSubscriptions: Int?): Availability = when {
        activeSubscriptions == null -> probed(DUAL_SIM, AvailabilityStatus.NEEDS_PERMISSION)
        activeSubscriptions >= 2 -> probed(DUAL_SIM, AvailabilityStatus.AVAILABLE)
        else -> probed(DUAL_SIM, AvailabilityStatus.UNAVAILABLE)
    }

    /** NightJar's network type actions record each change into the window that marks it. */
    fun ownNetTypeChange(): Availability = declared(OWN_NET_TYPE_CHANGE, AvailabilityStatus.AVAILABLE)

    /** The country table is code in the identity detector, so it is always present. */
    fun countryProfile(): Availability = declared(COUNTRY_PROFILE, AvailabilityStatus.AVAILABLE)
}
