package dev.nightjar.mast.dal.registry.resolve

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.registry.capability.CapabilityMerger
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SERVING
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.avail
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.backend
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.inputs
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.PluginRejected
import dev.nightjar.mast.dal.registry.resolve.ResolveFixtures.TestPlugin
import org.junit.Test

class PluginCompatibilityTest {

    private val core = CORE_API_LEVEL

    @Test
    fun aPluginInsideTheRangeIsAcceptedAndOneOutsideIsRefused() {
        val inside = TestPlugin("cipher_pack", apiLevels = core..core + 1)
        val above = TestPlugin("future_pack", version = 4, apiLevels = core + 1..core + 2)
        val below = TestPlugin("old_pack", version = 2, apiLevels = 0 until core)

        val result = PluginCompatibility.filter(listOf(above, inside, below), core)

        assertThat(result.accepted).containsExactly(inside)
        assertThat(result.rejected).containsExactly(
            PluginRejected("future_pack", 4, core + 1..core + 2, core),
            PluginRejected("old_pack", 2, 0 until core, core),
        ).inOrder()
        assertThat(result.droppedCount).isEqualTo(0)
    }

    @Test
    fun anEmptyRangeIsNeverCompatible() {
        val plugin = TestPlugin("broken_pack", apiLevels = core + 1..core)

        assertThat(PluginCompatibility.isCompatible(plugin.meta, core)).isFalse()
        assertThat(PluginCompatibility.filter(listOf(plugin), core).accepted).isEmpty()
    }

    @Test
    fun theResultDoesNotDependOnTheInputOrder() {
        val plugins = (0 until 10).map { TestPlugin("pack_$it", apiLevels = if (it % 3 == 0) 9..9 else core..core) }

        val expected = PluginCompatibility.filter(plugins, core)

        assertThat(PluginCompatibility.filter(plugins.reversed(), core)).isEqualTo(expected)
    }

    @Test
    fun refusedPluginsAboveTheLimitAreCounted() {
        val plugins = (0 until CapabilityMerger.MAX_RECORDED + 5).map { TestPlugin("pack_$it", apiLevels = 9..9) }

        val result = PluginCompatibility.filter(plugins, core)

        assertThat(result.rejected).hasSize(CapabilityMerger.MAX_RECORDED)
        assertThat(result.droppedCount).isEqualTo(5)
    }

    @Test
    fun aRefusedBackendIsNotMergedAndHealthSeesItWithTheOtherRefusals() {
        val refusedBackend = backend("future_bridge", SERVING to avail(AvailabilityStatus.AVAILABLE), apiLevels = 5..6)
        val merge = CapabilityMerger.merge(inputs(refusedBackend))
        val analyzers = PluginCompatibility.filter(listOf(TestPlugin("future_pack", apiLevels = 5..6)), core)

        // The refused backend's capability is not merged.
        assertThat(merge.availability[SERVING]?.availability?.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)

        val health = PluginCompatibility.healthReport(merge.report, listOf(analyzers))

        assertThat(health.rejected.map { it.id }).containsExactly("future_bridge", "future_pack").inOrder()
        assertThat(health.rejected.first()).isEqualTo(PluginRejected("future_bridge", 1, 5..6, core))
        assertThat(health.droppedCount).isEqualTo(0)
    }

    @Test
    fun theHealthReportIsBoundedAndShowsEachRefusalOneTime() {
        val first = PluginCompatibility.filter((0 until 40).map { TestPlugin("a_$it", apiLevels = 9..9) }, core)
        val second = PluginCompatibility.filter((0 until 40).map { TestPlugin("b_$it", apiLevels = 9..9) }, core)
        val repeated = PluginCompatibility.filter(listOf(TestPlugin("a_0", apiLevels = 9..9)), core)

        val emptyReport = CapabilityMerger.merge(inputs()).report

        val health = PluginCompatibility.healthReport(emptyReport, listOf(first, second, repeated))

        assertThat(health.rejected).hasSize(CapabilityMerger.MAX_RECORDED)
        assertThat(health.droppedCount).isEqualTo(80 - CapabilityMerger.MAX_RECORDED)
    }
}
