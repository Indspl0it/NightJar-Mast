package dev.nightjar.mast.policy.merge

import dev.nightjar.mast.policy.model.FeatureValue

/** The resolved desired value of one feature. Only a [Value] can produce an enforcement plan. */
sealed interface Resolution {
    /** The text form that the desired state entry holds. */
    val wire: String

    /** True when the enforcement runtime may plan a change for this resolution. */
    val producesPlan: Boolean

    /** The feature should have [value]. */
    data class Value(val value: FeatureValue) : Resolution {
        override val wire: String get() = value.wire
        override val producesPlan: Boolean get() = true
    }

    /** The feature cannot work now. [reason] says why, for example `ctl.nv.write:unavailable`. */
    data class Unavailable(val reason: String) : Resolution {
        override val wire: String get() = "unavailable:$reason"
        override val producesPlan: Boolean get() = false
    }
}

/** The layer of the merge that decided a feature, highest priority first. */
enum class MergeLayer(val key: String) {
    SAFETY("safety"),
    LOCKDOWN("lockdown"),
    OVERRIDE("override"),
    OVERLAY("overlay"),
    PRESET("preset"),
}

/**
 * The result for one feature.
 *
 * @property key The feature key.
 * @property resolution The resolved value.
 * @property layer The layer that decided it.
 * @property overlayId The overlay that decided it, when [layer] is [MergeLayer.OVERLAY].
 */
data class ResolvedFeature(
    val key: String,
    val resolution: Resolution,
    val layer: MergeLayer,
    val overlayId: String? = null,
) {
    /** The source text of the desired state entry, for example `preset` or `overlay:attack-1`. */
    val source: String get() = if (overlayId != null) "${layer.key}:$overlayId" else layer.key
}
