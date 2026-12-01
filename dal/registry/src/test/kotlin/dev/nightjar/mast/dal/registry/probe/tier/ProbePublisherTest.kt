package dev.nightjar.mast.dal.registry.probe.tier

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport
import dev.nightjar.mast.dal.registry.resolve.RegistryFeatureResolver
import dev.nightjar.mast.dal.registry.resolve.Resolution
import dev.nightjar.mast.dal.registry.resolve.ResolveFixtures
import org.junit.Test

/** Publishing a probe report makes the registry recompute, and the feature matrix follows. */
class ProbePublisherTest {

    private val root = CapabilityId("sys.root")
    private val module = CapabilityId("sys.boot_module")
    private val hook = CapabilityId("sys.lsposed.phone")
    private val qdb = CapabilityId("data.qdb.matched")

    @Test
    fun publishedReportReachesTheMapAndTheMatrix() {
        val registry = CapabilityRegistry()
        val resolver = RegistryFeatureResolver(registry)
        val feature = ResolveFixtures.feature(id = "needs_root", all = setOf(root))
        val before = resolver.matrix(listOf(feature)).rows.single().resolution
        assertThat(before).isInstanceOf(Resolution.Blocked::class.java)

        ProbePublisher.publish(TierFixtures.report(), registry)

        assertThat(registry.inputs.install.level).isEqualTo(InstallLevel.L3)
        assertThat(registry.inputs.install.hookLoaded).isTrue()
        assertThat(registry[root]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
        val after = resolver.matrix(listOf(feature)).rows.single().resolution
        assertThat(after).isInstanceOf(Resolution.Available::class.java)
    }

    @Test
    fun unknownRootGivesNoLevelAndAnInconclusiveProbe() {
        val registry = CapabilityRegistry()
        ProbePublisher.publish(TierFixtures.report(overrides = mapOf(ProbeCheck.ROOT to CheckStatus.UNKNOWN)), registry)
        assertThat(registry.inputs.install.level).isNull()
        assertThat(registry.inputs.runtime[root]?.outcome).isInstanceOf(ProbeOutcome.Inconclusive::class.java)
        assertThat(registry[root]?.isUsable).isNotEqualTo(true)
    }

    @Test
    fun aLevelThatTheBringUpSetIsKept() {
        val start = CapabilityRegistry().inputs.copy(install = InstallState(InstallLevel.L3, hookLoaded = true))
        val report = TierFixtures.report(
            overrides = mapOf(
                ProbeCheck.ROOT to CheckStatus.SUPPORTED,
                ProbeCheck.INSTALL_L2 to CheckStatus.UNKNOWN,
                ProbeCheck.INSTALL_L3 to CheckStatus.UNKNOWN,
            ),
        )
        val inputs = ProbePublisher.apply(start, report)
        assertThat(inputs.install.level).isEqualTo(InstallLevel.L3)
        assertThat(inputs.install.hookLoaded).isTrue()
    }

    @Test
    fun eachStatusMapsToAProbeOutcome() {
        val report = TierFixtures.report(
            overrides = mapOf(
                ProbeCheck.ROOT to CheckStatus.SUPPORTED,
                ProbeCheck.INSTALL_L2 to CheckStatus.NOT_SUPPORTED,
                ProbeCheck.INSTALL_L3 to CheckStatus.UNKNOWN,
                ProbeCheck.QDB to CheckStatus.PARTIAL,
            ),
        )
        val inputs = ProbePublisher.apply(CapabilityRegistry().inputs, report)
        assertThat(inputs.runtime[root]?.outcome).isEqualTo(ProbeOutcome.Passed)
        assertThat(inputs.runtime[module]?.outcome).isInstanceOf(ProbeOutcome.Failed::class.java)
        assertThat(inputs.runtime[hook]?.outcome).isInstanceOf(ProbeOutcome.Inconclusive::class.java)
        assertThat(inputs.runtime[qdb]?.outcome).isInstanceOf(ProbeOutcome.Degraded::class.java)
        assertThat(inputs.install.level).isEqualTo(InstallLevel.L1)
        assertThat(inputs.install.hookLoaded).isFalse()
    }

    @Test
    fun installLevelNeedsEveryLowerLevel() {
        val hookWithoutModule =
            TierFixtures.report(overrides = mapOf(ProbeCheck.INSTALL_L2 to CheckStatus.NOT_SUPPORTED))
        assertThat(ProbePublisher.installState(hookWithoutModule).level).isEqualTo(InstallLevel.L1)
        val moduleOnly = TierFixtures.report(overrides = mapOf(ProbeCheck.INSTALL_L3 to CheckStatus.NOT_SUPPORTED))
        assertThat(ProbePublisher.installState(moduleOnly).level).isEqualTo(InstallLevel.L2)
        val noRoot = TierFixtures.report(overrides = mapOf(ProbeCheck.ROOT to CheckStatus.NOT_SUPPORTED))
        assertThat(ProbePublisher.installState(noRoot).level).isNull()
    }

    @Test
    fun otherRuntimeProbesStay() {
        val other = CapabilityId("obs.radio.power")
        val registry = CapabilityRegistry()
        registry.setRuntimeProbe(other, RuntimeProbe("other_probe", ProbeOutcome.Passed))
        ProbePublisher.publish(TierFixtures.report(), registry)
        assertThat(registry.inputs.runtime[other]).isEqualTo(RuntimeProbe("other_probe", ProbeOutcome.Passed))
    }

    private val dualSim = CapabilityId("ctx.sim.dual_active")

    private fun simReport(slots: Int?, present: Int?, status: CheckStatus = CheckStatus.SUPPORTED): ProbeReport {
        val report = TierFixtures.report(overrides = mapOf(ProbeCheck.SIM_COUNT to status))
        return report.copy(facts = report.facts.copy(simSlots = slots, simPresent = present))
    }

    private fun dualSimOutcome(report: ProbeReport): ProbeOutcome? =
        ProbePublisher.apply(CapabilityRegistry().inputs, report).runtime[dualSim]?.outcome

    @Test
    fun twoPresentSimsPassTheDualSimProbe() {
        assertThat(dualSimOutcome(simReport(slots = 2, present = 2))).isEqualTo(ProbeOutcome.Passed)
        assertThat(dualSimOutcome(simReport(slots = 3, present = 3))).isEqualTo(ProbeOutcome.Passed)
    }

    @Test
    fun zeroOrOnePresentSimFailsTheDualSimProbe() {
        val failed = ProbeOutcome.Failed(MergeReasons.NOT_PROVIDED)
        assertThat(dualSimOutcome(simReport(slots = 2, present = 1))).isEqualTo(failed)
        assertThat(dualSimOutcome(simReport(slots = 2, present = 0))).isEqualTo(failed)
        assertThat(dualSimOutcome(simReport(slots = 1, present = 1))).isEqualTo(failed)
    }

    @Test
    fun anUnknownSimCountIsInconclusive() {
        val inconclusive = ProbeOutcome.Inconclusive(MergeReasons.PROBE_INCONCLUSIVE)
        assertThat(dualSimOutcome(simReport(slots = null, present = null))).isEqualTo(inconclusive)
        // An unknown check wins over stale facts: it never reads as two SIMs.
        assertThat(dualSimOutcome(simReport(slots = 2, present = 2, status = CheckStatus.UNKNOWN)))
            .isEqualTo(inconclusive)
    }

    @Test
    fun theDualSimProbeKeepsTheSimCountCheckName() {
        val probe = ProbePublisher.apply(
            CapabilityRegistry().inputs,
            simReport(slots = 2, present = 2),
        ).runtime[dualSim]
        assertThat(probe?.probeId).isEqualTo(ProbePublisher.PROBE_ID_PREFIX + ProbeCheck.SIM_COUNT.key)
    }

    @Test
    fun aPublishedDualSimMakesTheCapabilityAvailable() {
        val registry = CapabilityRegistry()
        ProbePublisher.publish(simReport(slots = 2, present = 2), registry)
        assertThat(registry[dualSim]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
        ProbePublisher.publish(simReport(slots = 2, present = 1), registry)
        assertThat(registry[dualSim]?.isUsable).isNotEqualTo(true)
    }

    @Test
    fun publishingTheSameReportTwiceChangesNothing() {
        val registry = CapabilityRegistry()
        ProbePublisher.publish(TierFixtures.report(), registry)
        val first = registry.availability.value
        ProbePublisher.publish(TierFixtures.report(), registry)
        assertThat(registry.availability.value).isSameInstanceAs(first)
    }
}
