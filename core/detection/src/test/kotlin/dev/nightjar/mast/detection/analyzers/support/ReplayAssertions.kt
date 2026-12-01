package dev.nightjar.mast.detection.analyzers.support

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker

/**
 * Replays the fixture [name] of [detector] through [analyzer] and checks that the findings are
 * exactly the expected ones, in order, with their evidence. Returns the replay result for more checks.
 *
 * @param world the replay context. The fixture context line is applied to it.
 * @param endNs the time of a last timer tick, or null for none.
 */
internal fun replayFixture(
    analyzer: CompiledAnalyzer,
    detector: String,
    name: String,
    world: ReplayWorld = ReplayWorld(),
    endNs: Long? = null,
): ReplayResult {
    val fixture = AnalyzerFixtures.read(detector, name)
    val result = AnalyzerReplay(analyzer, world).run(fixture, endNs)
    assertWithMessage("findings of fixture $name")
        .that(result.asExpected)
        .containsExactlyElementsIn(fixture.expected)
        .inOrder()
    assertWithMessage("failed steps in fixture $name").that(result.stats.failures).isEqualTo(0)
    return result
}

/**
 * Checks the unavailable states of [descriptor] with the real activation planner:
 *
 * - With every capability available, the analyzer is scheduled.
 * - For each state in the descriptor `unavailable` list and each required capability: a required
 *   capability with that status blocks the analyzer (a degraded one still lets it run), and the
 *   reason is a string of the detector strings file named `<detector>_unavailable_*`.
 * - A required capability that the registry does not know blocks the analyzer.
 *
 * Returns the descriptor for more checks.
 */
internal fun checkUnavailableStates(analyzer: CompiledAnalyzer, detector: String): AnalyzerDescriptor {
    val descriptor = analyzer.descriptor
    val strings = BundledAnalyzers.stringNames(detector)
    val all = ActivationPlanner.evaluate(listOf(analyzer), activationInputs(descriptor))
    assertWithMessage("${descriptor.id} with every capability").that(all.activeIds).containsExactly(descriptor.id)

    assertThat(descriptor.unavailable).isNotEmpty()
    for (reason in descriptor.unavailable) {
        assertThat(reason.resourceName).startsWith("${detector}_unavailable_")
        assertWithMessage("strings_$detector.xml").that(strings).contains(reason.resourceName)
        for (id in descriptor.requires.all) {
            val inputs = activationInputs(descriptor, mapOf(id.value to reason.state.status))
            val activation = ActivationPlanner.evaluate(listOf(analyzer), inputs).of(descriptor.id)
            val blockers = activation?.blockers.orEmpty()
            if (reason.state.status == AvailabilityStatus.DEGRADED) {
                assertWithMessage("${id.value} degraded").that(blockers).isEmpty()
            } else {
                assertWithMessage("${id.value} ${reason.state.status}")
                    .that(blockers).contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, id.value))
            }
        }
    }

    for (id in descriptor.requires.all) {
        val inputs = activationInputs(descriptor).let { full ->
            full.copy(capabilities = full.capabilities - id, providedEventTypes = full.providedEventTypes - id)
        }
        val activation = ActivationPlanner.evaluate(listOf(analyzer), inputs).of(descriptor.id)
        assertWithMessage("${id.value} not known")
            .that(activation?.blockers.orEmpty()).contains(Blocker(BlockReason.CAPABILITY_UNKNOWN, id.value))
    }
    return descriptor
}

/**
 * The reason that Device check shows when a required capability of [descriptor] is unavailable.
 * Fails when the descriptor has none.
 */
internal fun unavailableReasonKey(descriptor: AnalyzerDescriptor): String =
    unavailableReason(descriptor, AvailabilityStatus.UNAVAILABLE)?.resourceName
        ?: throw AssertionError("${descriptor.id} has no unavailable reason")
