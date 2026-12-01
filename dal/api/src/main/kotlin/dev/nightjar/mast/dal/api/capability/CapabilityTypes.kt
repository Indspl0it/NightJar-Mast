package dev.nightjar.mast.dal.api.capability

/**
 * The group a capability belongs to. The [prefix] is the first segment of every ID in the group.
 *
 * @since apiLevel 1
 */
public enum class CapabilityKind(public val prefix: String) {
    /**
     * Platform and install state, for example root or the boot module.
     *
     * @since apiLevel 1
     */
    SYS("sys"),

    /**
     * Observations: events that a backend can report.
     *
     * @since apiLevel 1
     */
    OBS("obs"),

    /**
     * Controls: actions that a backend can apply.
     *
     * @since apiLevel 1
     */
    CTL("ctl"),

    /**
     * Facts that the app derives from its own history.
     *
     * @since apiLevel 1
     */
    CTX("ctx"),

    /**
     * Vendor-specific capabilities, declared by an OEM module.
     *
     * @since apiLevel 1
     */
    OEM("oem"),

    /**
     * Bundled data that a feature needs.
     *
     * @since apiLevel 1
     */
    DATA("data"),

    /**
     * Reserved for standards that no backend provides yet.
     *
     * @since apiLevel 1
     */
    FUTURE("future"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the kind for [prefix]. Throws [IllegalArgumentException] for an unknown prefix.
         *
         * @since apiLevel 1
         */
        public fun fromPrefix(prefix: String): CapabilityKind {
            val kind = entries.firstOrNull { it.prefix == prefix }
            return requireNotNull(kind) { "Unknown capability prefix: $prefix" }
        }
    }
}

/**
 * The install level that a capability needs at minimum.
 * L1 is root with the bridge, L2 adds the boot module, L3 adds the LSPosed module.
 *
 * @since apiLevel 1
 */
public enum class InstallLevel {
    /** @since apiLevel 1 */
    L1,

    /** @since apiLevel 1 */
    L2,

    /** @since apiLevel 1 */
    L3,
}

/**
 * The data-source tier of a phone, as the capability probe assigns it.
 *
 * @since apiLevel 1
 */
public enum class Tier {
    /**
     * Root with the modem diagnostic port, encrypted radio logs, and a reference profile with its
     * OEM extension.
     *
     * @since apiLevel 1
     */
    T1,

    /**
     * Root with the modem diagnostic port and plain radio and network messages in the modem log.
     *
     * @since apiLevel 1
     */
    T2,

    /**
     * Root with the modem diagnostic port, encrypted radio logs, and no reference profile.
     *
     * @since apiLevel 1
     */
    T3,

    /**
     * No root or no diagnostic port, but the Android radio interface security events work.
     *
     * @since apiLevel 1
     */
    T4,

    /**
     * No root or no diagnostic port, and only framework and public APIs work.
     *
     * @since apiLevel 1
     */
    T5,
}

/**
 * Whether a capability works on this phone now, as the registry reports it.
 *
 * @since apiLevel 1
 */
public enum class AvailabilityStatus {
    /**
     * The capability works.
     *
     * @since apiLevel 1
     */
    AVAILABLE,

    /**
     * The capability does not work on this phone.
     *
     * @since apiLevel 1
     */
    UNAVAILABLE,

    /**
     * The capability works after the user installs a higher level (see [Availability.requiredLevel]).
     *
     * @since apiLevel 1
     */
    NEEDS_INSTALL,

    /**
     * The capability works after the user grants a permission.
     *
     * @since apiLevel 1
     */
    NEEDS_PERMISSION,

    /**
     * A backend declares the capability, but no probe has confirmed it yet.
     *
     * @since apiLevel 1
     */
    UNVERIFIED,

    /**
     * The capability works with reduced coverage or accuracy.
     *
     * @since apiLevel 1
     */
    DEGRADED,
}

/**
 * How the registry knows the [AvailabilityStatus].
 *
 * @since apiLevel 1
 */
public enum class AvailabilityConfidence {
    /**
     * A probe on this phone confirmed the status.
     *
     * @since apiLevel 1
     */
    PROBED,

    /**
     * A backend or device profile declares the status.
     *
     * @since apiLevel 1
     */
    DECLARED,

    /**
     * The registry derived the status from other facts, for example the catalog defaults.
     *
     * @since apiLevel 1
     */
    INFERRED,
}

/**
 * The availability of one capability.
 *
 * @property status Whether the capability works now.
 * @property reasonKey The string resource key that explains the status, for example
 *   [CapabilityReasons.FUTURE_STANDARD].
 * @property requiredLevel The install level that makes the capability work, or null when no level change helps.
 * @property confidence How the registry knows the status.
 * @since apiLevel 1
 */
public data class Availability(
    public val status: AvailabilityStatus,
    public val reasonKey: String,
    public val requiredLevel: InstallLevel?,
    public val confidence: AvailabilityConfidence,
)

/**
 * The capabilities that a feature or analyzer needs.
 *
 * @property all Every one of these must be available.
 * @property any At least one of these must be available. An empty set adds no condition.
 * @since apiLevel 1
 */
public data class CapabilityRequirement(
    public val all: Set<CapabilityId> = emptySet(),
    public val any: Set<CapabilityId> = emptySet(),
) {
    /**
     * Every capability this requirement names.
     *
     * @since apiLevel 1
     */
    public val ids: Set<CapabilityId>
        get() = all + any

    /**
     * True when [available] holds every ID in [all] and, if [any] is not empty, one ID in [any].
     *
     * @since apiLevel 1
     */
    public fun isSatisfiedBy(available: Set<CapabilityId>): Boolean =
        available.containsAll(all) && (any.isEmpty() || any.any { it in available })

    /**
     * The first capability that keeps this requirement from being met, or null when it is met. [isUsable]
     * says whether a capability works now. The IDs of [all] are checked in sorted order; when none of
     * [any] works, the first of [any] in sorted order is named. It is the one check of "is this feature
     * available": the Protect screen and the policy merge both use it, so they cannot disagree.
     *
     * @since apiLevel 1
     */
    public fun firstUnmet(isUsable: (CapabilityId) -> Boolean): CapabilityId? {
        all.sortedBy { it.value }.firstOrNull { !isUsable(it) }?.let { return it }
        return if (any.isNotEmpty() && any.none(isUsable)) any.minByOrNull { it.value } else null
    }
}

/**
 * One row of the capability catalog.
 *
 * @property id The capability ID.
 * @property kind The kind that the ID prefix names.
 * @property minInstallLevel The lowest install level at which the capability can work.
 * @property typicalTiers The data-source tiers on which the capability is typically present.
 * @property radioWrite True when the capability changes modem or network behaviour and so must go
 *   through the guarded writer and the enforcement journal.
 * @property descriptionKey The string resource key of the short description.
 * @since apiLevel 1
 */
public data class CapabilityDescriptor(
    public val id: CapabilityId,
    public val minInstallLevel: InstallLevel,
    public val typicalTiers: Set<Tier>,
    public val radioWrite: Boolean,
    public val descriptionKey: String,
) {
    /** @since apiLevel 1 */
    public val kind: CapabilityKind
        get() = id.kind
}
