package dev.nightjar.mast.app.wiring.policy

import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository

/**
 * Builds the policy merge inputs of every SIM from what the app has now.
 *
 * - Level and manual lockdown: the policy state repository (Guard when nothing is stored).
 * - Capabilities and install levels: the capability registry.
 * - Shield overrides, trigger overlays, proof flags and safety holds: none are wired yet, so they
 *   are empty.
 *
 * @param availability The current status of each capability. A capability that is missing is unknown.
 * @param installLevels The install levels that are present now.
 * @param requirements The capability requirement of each feature, by feature key. The merge judges a feature by it.
 */
class PolicyMergeInputsAssembler(
    private val slots: List<SimSlot>,
    private val repository: PolicyStateRepository,
    private val clock: PolicyClock,
    private val availability: () -> Map<CapabilityId, AvailabilityStatus>,
    private val installLevels: () -> Set<InstallLevel>,
    private val requirements: suspend () -> Map<String, CapabilityRequirement> = { emptyMap() },
) : PolicyMergeInputsSource {

    override suspend fun inputs(): List<MergeInputs> {
        val now = clock.wallMs()
        val caps = availability()
        val levels = installLevels()
        val needs = requirements()
        return slots.map { sim ->
            val state = repository.load(sim)
            MergeInputs(
                sim = sim,
                level = state.level,
                lockdownActive = state.lockdown != null,
                availability = caps,
                installLevels = levels,
                requirements = needs,
                nowMs = now,
            )
        }
    }

    companion object {
        /**
         * The install levels that one detected level stands for. Root with the bridge (L1) is the
         * base of the others; L2 and L3 are counted only when detected, never one from the other.
         */
        fun levelsOf(detected: InstallLevel?): Set<InstallLevel> = when (detected) {
            null -> emptySet()
            InstallLevel.L1 -> setOf(InstallLevel.L1)
            else -> setOf(InstallLevel.L1, detected)
        }
    }
}
