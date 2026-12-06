package dev.nightjar.mast.hook.host

import dev.nightjar.mast.dal.api.capability.CapabilityId

/**
 * The capabilities that a hook supplies when it installed in a hooked process, by hook id.
 *
 * A hook that is installed gives its events to the app, so the capability that those events carry
 * is available on a phone where the hook-free probes find the framework closed. The table lists
 * only hooks that make events for a catalog capability. A hook that only changes behaviour, or only
 * reports its own health, is not in it.
 */
object HookCapabilities {
    /** The non-framework location notices of the system server: `GnssVisibilityControl.reportNfwNotification`. */
    val NFW_LOCATION: CapabilityId = CapabilityId("obs.loc.nfw")

    /** The capability of each hook id. */
    val BY_HOOK: Map<String, CapabilityId> = mapOf(
        "aosp_nfw_location" to NFW_LOCATION,
    )

    /** Every capability that a hook can supply. */
    val ALL: Set<CapabilityId> = BY_HOOK.values.toSet()

    /** The capabilities of the hooks in [hookIds]. */
    fun of(hookIds: Collection<String>): Set<CapabilityId> = hookIds.mapNotNullTo(LinkedHashSet()) { BY_HOOK[it] }
}
