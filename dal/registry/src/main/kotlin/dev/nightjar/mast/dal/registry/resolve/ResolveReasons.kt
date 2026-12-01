package dev.nightjar.mast.dal.registry.resolve

import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.MergeReasons

/**
 * The reason keys that feature resolution can return. Each key has an English string in
 * `strings_registry_reasons.xml` of this module.
 */
object ResolveReasons {
    /** The feature descriptor has an error, or two descriptors use the same feature name. */
    const val INVALID_FEATURE: String = "cap_reason_invalid_feature"

    /** Root access is denied, absent or not known, so the root bridge cannot run. */
    const val NO_ROOT: String = "cap_reason_no_root"

    /** The root bridge runs, but the modem has no DIAG service. */
    const val NO_DIAG: String = "cap_reason_no_diag"

    /**
     * The keys of the control claims that the app makes (bridge not connected, no profile entry,
     * no action, not implemented, Android too old, restore not proven). They reach the registry as
     * claim reasons and have their text in this module, so a screen must show them as they are.
     */
    val CONTROL: List<String> = listOf(
        "cap_reason_bridge_not_connected",
        "cap_reason_profile_no_entry",
        "cap_reason_no_action",
        "cap_reason_not_implemented",
        "cap_reason_android_too_old",
        "cap_reason_restore_not_proven",
    )

    /**
     * Every key that resolution can return: the catalog keys, the merge keys, the bridge absence
     * keys ([NO_ROOT], [NO_DIAG]), [INVALID_FEATURE] and the control claim keys ([CONTROL]).
     */
    val all: List<String> =
        (CapabilityReasons.all + MergeReasons.all + NO_ROOT + NO_DIAG + INVALID_FEATURE + CONTROL).distinct()

    private val known: Set<String> = all.toSet()

    /**
     * Returns [key] when it has a string. Otherwise, for example for a key that a runtime probe
     * made up, returns the default key of [status], so the screen always has text to show.
     */
    fun displayable(key: String, status: AvailabilityStatus, level: InstallLevel?): String =
        if (key in known) key else MergeReasons.defaultFor(status, level)
}
