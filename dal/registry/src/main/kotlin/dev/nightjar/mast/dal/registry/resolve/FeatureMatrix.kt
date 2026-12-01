package dev.nightjar.mast.dal.registry.resolve

import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.MergedAvailability

/**
 * One feature in the matrix.
 *
 * @property featureId The feature name from the descriptor.
 * @property kind Detector, enforcement or platform.
 * @property category The feature category.
 * @property title The string reference of the feature title.
 * @property resolution Whether the feature can run now, and if not, why.
 */
data class FeatureMatrixRow(
    val featureId: String,
    val kind: FeatureKind,
    val category: FeatureCategory,
    val title: StringRef,
    val resolution: Resolution,
)

/**
 * The per-feature availability list that onboarding, Health and the compatibility matrix show.
 *
 * @property rows One row per feature name, sorted by name.
 * @property droppedCount The number of features above [MAX_FEATURES] that the matrix does not show.
 */
data class FeatureMatrix(val rows: List<FeatureMatrixRow>, val droppedCount: Int) {
    /** The rows of features that can run now. */
    val available: List<FeatureMatrixRow>
        get() = rows.filter { it.resolution is Resolution.Available }

    /** The rows of features that cannot run now. */
    val blocked: List<FeatureMatrixRow>
        get() = rows.filter { it.resolution is Resolution.Blocked }

    companion object {
        /** The most features that one matrix shows. */
        const val MAX_FEATURES: Int = 512

        private val LABEL_ORDER: Comparator<FeatureDescriptor> = compareBy<FeatureDescriptor> { it.title.value }
            .thenBy { it.kind.ordinal }
            .thenBy { it.category.ordinal }

        /**
         * Builds the matrix for [features]. The result does not depend on the input order.
         *
         * When two or more descriptors use one feature name, the matrix shows one row for that name
         * and marks it blocked with [ResolveReasons.INVALID_FEATURE], because the app cannot know
         * which descriptor is right. Features above [MAX_FEATURES], by name order, are counted in
         * [droppedCount] and not shown.
         */
        fun build(
            features: Collection<FeatureDescriptor>,
            availability: Map<CapabilityId, MergedAvailability>,
            installLevel: InstallLevel?,
        ): FeatureMatrix {
            val groups = features.groupBy { it.id }.toSortedMap()
            val rows = ArrayList<FeatureMatrixRow>(minOf(groups.size, MAX_FEATURES))
            for ((id, group) in groups) {
                if (rows.size >= MAX_FEATURES) break
                // A stable choice of descriptor for the row labels when names repeat.
                val first = group.minWith(LABEL_ORDER)
                val resolution = if (group.size > 1) {
                    FeatureResolver.invalidFeature()
                } else {
                    FeatureResolver.resolve(first, availability, installLevel)
                }
                rows += FeatureMatrixRow(id, first.kind, first.category, first.title, resolution)
            }
            return FeatureMatrix(rows, groups.size - rows.size)
        }
    }
}
