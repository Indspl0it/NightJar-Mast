package dev.nightjar.mast.dal.registry.capability

import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel

/**
 * Reason keys that the merge engine adds to the frozen keys in [CapabilityReasons].
 *
 * Each key is a string resource name. The feature-resolution part of the registry owns the English
 * text for these keys.
 */
object MergeReasons {
    /** No backend, extension, probe or profile mentions the capability. */
    const val NOT_PROVIDED: String = "cap_reason_not_provided"

    /** A runtime probe on this phone failed. */
    const val PROBE_FAILED: String = "cap_reason_probe_failed"

    /** The modem of this phone answered a test call with "not supported". */
    const val MODEM_UNSUPPORTED: String = "cap_reason_modem_unsupported"

    /** A runtime probe on this phone gave no clear result, for example because it timed out. */
    const val PROBE_INCONCLUSIVE: String = "cap_reason_probe_inconclusive"

    /** The registry does not know the install level yet. */
    const val INSTALL_LEVEL_UNKNOWN: String = "cap_reason_install_level_unknown"

    /** Default key for an available capability when the input gives no valid key. */
    const val AVAILABLE: String = "cap_reason_available"

    /** Default key for a degraded capability when the input gives no valid key. */
    const val DEGRADED: String = "cap_reason_degraded"

    /** Default key for a capability that needs a permission when the input gives no valid key. */
    const val NEEDS_PERMISSION: String = "cap_reason_needs_permission"

    /** Default key for an unavailable capability when the input gives no valid key. */
    const val UNAVAILABLE: String = "cap_reason_unavailable"

    /** Every key that this object adds, in declaration order. */
    val all: List<String> = listOf(
        NOT_PROVIDED,
        PROBE_FAILED,
        MODEM_UNSUPPORTED,
        PROBE_INCONCLUSIVE,
        INSTALL_LEVEL_UNKNOWN,
        AVAILABLE,
        DEGRADED,
        NEEDS_PERMISSION,
        UNAVAILABLE,
    )

    /** The pattern of a valid reason key: lower case, digits and underscores, at most 64 characters. */
    val KEY_PATTERN: Regex = Regex("^[a-z][a-z0-9_]{0,63}$")

    /** True when [key] is a valid reason key. */
    fun isValid(key: String): Boolean = KEY_PATTERN.matches(key)

    /**
     * The key to use for [status] when an input gives no valid key. For a missing install level the
     * key names [level], or the boot module level when [level] is null.
     */
    fun defaultFor(status: AvailabilityStatus, level: InstallLevel?): String = when (status) {
        AvailabilityStatus.AVAILABLE -> AVAILABLE
        AvailabilityStatus.DEGRADED -> DEGRADED
        AvailabilityStatus.UNVERIFIED -> CapabilityReasons.UNVERIFIED
        AvailabilityStatus.NEEDS_PERMISSION -> NEEDS_PERMISSION
        AvailabilityStatus.NEEDS_INSTALL -> CapabilityReasons.forMissingLevel(level ?: InstallLevel.L2)
        AvailabilityStatus.UNAVAILABLE -> UNAVAILABLE
    }
}
