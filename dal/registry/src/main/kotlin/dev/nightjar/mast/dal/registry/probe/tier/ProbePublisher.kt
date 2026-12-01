package dev.nightjar.mast.dal.registry.probe.tier

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.CapabilityMerger
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.MergeResult
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport

/**
 * Publishes a probe report to the [CapabilityRegistry] in one update, so the registry recomputes
 * once and every reader of the merged map, including the feature matrix, sees the new results.
 *
 * It sets the runtime probe result of the root, boot module, hook and message database
 * capabilities, the two-SIM capability (from the number of present SIMs), and the install state. A check counts only when it is supported: an unknown check
 * gives an inconclusive probe and never an installed level.
 */
object ProbePublisher {
    /** The runtime probe name prefix in the registry. */
    const val PROBE_ID_PREFIX: String = "capability_probe_"

    /** The capability that each check confirms, with the reason key for a check that fails. */
    internal val TARGETS: Map<ProbeCheck, Pair<CapabilityId, String>> = mapOf(
        ProbeCheck.ROOT to (CapabilityId("sys.root") to CapabilityReasons.NEEDS_ROOT),
        ProbeCheck.INSTALL_L2 to (CapabilityId("sys.boot_module") to CapabilityReasons.NEEDS_BOOT_MODULE),
        ProbeCheck.INSTALL_L3 to (CapabilityId("sys.lsposed.phone") to CapabilityReasons.NEEDS_LSPOSED),
        ProbeCheck.QDB to (CapabilityId("data.qdb.matched") to CapabilityReasons.QDB_MISMATCH),
    )

    /** Publishes [report] to [registry] and returns the merge result. */
    fun publish(report: ProbeReport, registry: CapabilityRegistry): MergeResult =
        registry.update { inputs -> apply(inputs, report) }

    /** The inputs with the results of [report]. Inputs that do not come from the probe stay. */
    fun apply(inputs: MergeInputs, report: ProbeReport): MergeInputs {
        val runtime = LinkedHashMap(inputs.runtime)
        for ((check, target) in TARGETS) {
            val (id, failReason) = target
            // The registry holds a bounded number of runtime probes. A new one over the bound is
            // not added, as in CapabilityRegistry.setRuntimeProbe.
            if (id !in runtime && runtime.size >= CapabilityMerger.MAX_RUNTIME_PROBES) continue
            runtime[id] = RuntimeProbe(PROBE_ID_PREFIX + check.key, outcome(report.status(check), failReason))
        }
        if (DUAL_SIM in runtime || runtime.size < CapabilityMerger.MAX_RUNTIME_PROBES) {
            runtime[DUAL_SIM] = RuntimeProbe(PROBE_ID_PREFIX + ProbeCheck.SIM_COUNT.key, dualSimOutcome(report))
        }
        // The app bring-up sees root, the boot module and the hook link directly, so a level it
        // already set wins. The probe cannot see the hook or the module and would lower it.
        val install = if (inputs.install.level != null) inputs.install else installState(report)
        return inputs.copy(runtime = runtime, install = install)
    }

    /** The capability for two SIMs that are active at the same time. */
    internal val DUAL_SIM: CapabilityId = CapabilityId("ctx.sim.dual_active")

    /**
     * Whether [report] confirms two active SIMs. The SIM-count check passes whenever the phone
     * reports its slots, so the number of present SIMs decides: 2 or more passes, 0 or 1 fails.
     * An unknown SIM-count check or an unknown number of present SIMs is inconclusive, so an
     * unknown count never reads as two SIMs.
     */
    internal fun dualSimOutcome(report: ProbeReport): ProbeOutcome {
        val present = report.facts.simPresent
        return when {
            report.status(ProbeCheck.SIM_COUNT) == CheckStatus.UNKNOWN || present == null ->
                ProbeOutcome.Inconclusive(MergeReasons.PROBE_INCONCLUSIVE)

            present >= 2 -> ProbeOutcome.Passed

            else -> ProbeOutcome.Failed(MergeReasons.NOT_PROVIDED)
        }
    }

    /**
     * The install state that [report] confirms. L1 needs root, L2 also the boot module, L3 also
     * the hook. An unknown root gives an unknown level.
     */
    fun installState(report: ProbeReport): InstallState {
        val root = report.status(ProbeCheck.ROOT)
        val module = report.status(ProbeCheck.INSTALL_L2) == CheckStatus.SUPPORTED
        val hook = report.status(ProbeCheck.INSTALL_L3) == CheckStatus.SUPPORTED
        val level = when {
            root != CheckStatus.SUPPORTED -> null
            module && hook -> InstallLevel.L3
            module -> InstallLevel.L2
            else -> InstallLevel.L1
        }
        return InstallState(level = level, hookLoaded = hook)
    }

    private fun outcome(status: CheckStatus, failReason: String): ProbeOutcome = when (status) {
        CheckStatus.SUPPORTED -> ProbeOutcome.Passed
        CheckStatus.PARTIAL -> ProbeOutcome.Degraded(MergeReasons.DEGRADED)
        CheckStatus.NOT_SUPPORTED -> ProbeOutcome.Failed(failReason)
        CheckStatus.UNKNOWN -> ProbeOutcome.Inconclusive(MergeReasons.PROBE_INCONCLUSIVE)
    }
}
