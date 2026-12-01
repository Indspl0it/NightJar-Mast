package dev.nightjar.mast.dal.registry.compat

import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.resolve.Resolution

/** The value of one compatibility matrix cell. [label] is the exact text in the generated files. */
enum class CompatValue(val label: String) {
    PROVEN("Proven"),
    FEASIBLE("Feasible"),
    INVESTIGATE("Investigate"),
    NEEDS_L2("Needs L2"),
    NEEDS_L3("Needs L3"),
    NOT_AVAILABLE("Not available"),
    ;

    companion object {
        /** The value with [label], or null. */
        fun fromLabel(label: String): CompatValue? = entries.firstOrNull { it.label == label }
    }
}

/**
 * One cell: what one feature does on one device.
 *
 * @property value The cell value.
 * @property reason Why the feature is not available: a short reason name such as `needs_root`.
 *   Set exactly when [value] is [CompatValue.NOT_AVAILABLE].
 * @property declared True when no probe report backs the cell: it comes from the profile alone.
 */
data class CompatCell(val value: CompatValue, val reason: String? = null, val declared: Boolean = false) {
    init {
        require((value == CompatValue.NOT_AVAILABLE) == (reason != null)) {
            "A reason is set exactly for a feature that is not available."
        }
        require(reason == null || REASON.matches(reason)) { "A reason is a short lower case name." }
    }

    /** The cell text, for example `Not available (needs_root) (declared, not probed)`. */
    val text: String
        get() = buildString {
            append(value.label)
            if (reason != null) append(" (").append(reason).append(')')
            if (declared) append(DECLARED_SUFFIX)
        }

    /** True when [other] says the same about the feature, whatever the source. */
    fun sameOutcome(other: CompatCell): Boolean = value == other.value && reason == other.reason

    companion object {
        const val DECLARED_SUFFIX: String = " (declared, not probed)"
        private val REASON = Regex("[a-z0-9_]{1,64}")
    }
}

/** Maps registry results to cells. The probe report writer and the in-app view use the same rules. */
object CompatCells {

    /** The prefix of the reason keys of the catalog. The cell shows the name without it. */
    const val REASON_KEY_PREFIX: String = "cap_reason_"

    /**
     * The value of a feature that works, from its maturity. A plain-log-only feature that works
     * here is feasible. A design-only or unknown maturity reads as the most careful value.
     */
    fun forStatus(status: FeatureStatus?): CompatValue = when (status) {
        FeatureStatus.PROVEN -> CompatValue.PROVEN
        FeatureStatus.FEASIBLE, FeatureStatus.T2_ONLY -> CompatValue.FEASIBLE
        FeatureStatus.INVESTIGATE, FeatureStatus.DESIGN, null -> CompatValue.INVESTIGATE
    }

    /** The cell for a resolved feature. */
    fun fromResolution(resolution: Resolution, status: FeatureStatus?, declared: Boolean = false): CompatCell =
        when (resolution) {
            is Resolution.Available -> CompatCell(forStatus(status), declared = declared)

            is Resolution.Blocked -> when {
                resolution.status == AvailabilityStatus.NEEDS_INSTALL && resolution.requiredLevel == InstallLevel.L2 ->
                    CompatCell(CompatValue.NEEDS_L2, declared = declared)

                resolution.status == AvailabilityStatus.NEEDS_INSTALL && resolution.requiredLevel == InstallLevel.L3 ->
                    CompatCell(CompatValue.NEEDS_L3, declared = declared)

                else -> CompatCell(CompatValue.NOT_AVAILABLE, reasonName(resolution.reasonKey), declared)
            }
        }

    /** The short reason name for [key]: no catalog prefix, lower case, safe characters only. */
    fun reasonName(key: String): String {
        val name = key.removePrefix(REASON_KEY_PREFIX).lowercase().filter {
            it in 'a'..'z' || it in '0'..'9' ||
                it == '_'
        }
        return name.take(MAX_REASON_CHARS).ifEmpty { UNKNOWN_REASON }
    }

    const val UNKNOWN_REASON: String = "unknown"
    private const val MAX_REASON_CHARS = 64
}
