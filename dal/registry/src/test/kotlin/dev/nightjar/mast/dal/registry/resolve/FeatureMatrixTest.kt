package dev.nightjar.mast.dal.registry.resolve

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FAKE_BS_EVENT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FULL_INSTALL
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SERVING
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.avail
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.backend
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.inputs
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.resolve.ResolveFixtures.feature
import dev.nightjar.mast.dal.registry.resolve.ResolveFixtures.merged
import org.junit.Test

class FeatureMatrixTest {

    private val map = merged(inputs(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE))))

    @Test
    fun theMatrixHasOneRowPerFeatureSortedByName() {
        val features = listOf(
            feature(id = "watch_paging", all = setOf(FAKE_BS_EVENT)),
            feature(id = "cell_identity", all = setOf(SERVING)),
        )

        val matrix = FeatureMatrix.build(features, map, InstallLevel.L3)

        assertThat(matrix.rows.map { it.featureId }).containsExactly("cell_identity", "watch_paging").inOrder()
        assertThat(matrix.available.map { it.featureId }).containsExactly("cell_identity")
        assertThat(matrix.blocked.map { it.featureId }).containsExactly("watch_paging")
        assertThat(matrix.droppedCount).isEqualTo(0)
        val row = matrix.rows.first()
        assertThat(row.kind).isEqualTo(FeatureKind.DETECTOR)
        assertThat(row.title.value).isEqualTo("@string/feature_test_title")
    }

    @Test
    fun eachRowAgreesWithResolve() {
        val features = listOf(
            feature(id = "a_one", all = setOf(SERVING)),
            feature(id = "b_two", all = setOf(FAKE_BS_EVENT)),
            feature(id = "c_three", minLevel = InstallLevel.L3),
        )

        val matrix = FeatureMatrix.build(features, map, InstallLevel.L2)

        matrix.rows.forEach { row ->
            val descriptor = features.single { it.id == row.featureId }
            assertThat(row.resolution).isEqualTo(FeatureResolver.resolve(descriptor, map, InstallLevel.L2))
        }
    }

    @Test
    fun theMatrixDoesNotDependOnTheInputOrder() {
        val features = (0 until 20).map {
            feature(id = "feature_$it", all = if (it % 2 == 0) setOf(SERVING) else emptySet())
        }

        val expected = FeatureMatrix.build(features, map, InstallLevel.L1)

        assertThat(FeatureMatrix.build(features.reversed(), map, InstallLevel.L1)).isEqualTo(expected)
        val shuffled = features.shuffled(kotlin.random.Random(3))
        assertThat(FeatureMatrix.build(shuffled, map, InstallLevel.L1)).isEqualTo(expected)
    }

    @Test
    fun aRepeatedFeatureNameGivesOneBlockedRow() {
        val features = listOf(
            feature(id = "cell_identity", all = setOf(SERVING), title = "@string/title_b"),
            feature(id = "cell_identity", all = setOf(SERVING), title = "@string/title_a"),
        )

        val matrix = FeatureMatrix.build(features, map, InstallLevel.L3)

        assertThat(matrix.rows).hasSize(1)
        val row = matrix.rows.single()
        assertThat(row.resolution).isEqualTo(FeatureResolver.invalidFeature())
        assertThat(row.title.value).isEqualTo("@string/title_a")
    }

    @Test
    fun featuresAboveTheLimitAreCounted() {
        val features = (0 until FeatureMatrix.MAX_FEATURES + 7).map {
            feature(id = "feature_" + it.toString().padStart(4, '0'))
        }

        val matrix = FeatureMatrix.build(features, map, InstallLevel.L1)

        assertThat(matrix.rows).hasSize(FeatureMatrix.MAX_FEATURES)
        assertThat(matrix.droppedCount).isEqualTo(7)
        assertThat(matrix.rows.last().featureId).isEqualTo("feature_0511")
    }

    @Test
    fun anEmptyFeatureListGivesAnEmptyMatrix() {
        assertThat(FeatureMatrix.build(emptyList(), map, null)).isEqualTo(FeatureMatrix(emptyList(), 0))
    }

    @Test
    fun theRegistryMatrixFollowsTheRegistry() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))
        val resolver = RegistryFeatureResolver(registry)
        val features = listOf(feature(id = "cell_identity", all = setOf(SERVING)))

        assertThat(resolver.matrix(features).available).isEmpty()

        registry.putProvider(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE)))

        assertThat(resolver.matrix(features).available.map { it.featureId }).containsExactly("cell_identity")
    }
}
