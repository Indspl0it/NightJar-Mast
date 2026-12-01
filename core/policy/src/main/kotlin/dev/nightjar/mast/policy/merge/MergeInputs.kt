package dev.nightjar.mast.policy.merge

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay

/**
 * Everything that the merge of one SIM reads. The merge reads nothing else: no clock, no store and
 * no service, so the same inputs always give the same output.
 *
 * @property sim The SIM.
 * @property level The protection level of the SIM.
 * @property lockdownActive True while a manual lockdown is active for the SIM.
 * @property overrides The shield overrides of the user, by feature key.
 * @property overlays The trigger overlays. Overlays for other SIMs or outside their time are skipped.
 * @property availability The status of each capability, from the capability registry. A capability
 *   that is not in the map is unknown, and unknown never counts as working.
 * @property installLevels The install levels that are present.
 * @property requirements The capability requirement of each feature, by feature key, from the feature
 *   descriptors. A feature with an entry here is judged by it alone: the same check that the Protect
 *   screen uses. A feature without an entry is judged by the capabilities of its preset entry.
 * @property proofs The proof flags that are true, for example `lpp_gating.restore_proven`.
 * @property safetyHolds Features that a safety rule holds back now (no backup, rate limit), with the reason, by feature key.
 * @property nowMs The wall-clock time of the merge, given by the caller. It decides which overlays
 *   are active and is the computed time of the desired state entries.
 */
data class MergeInputs(
    val sim: SimSlot,
    val level: Level,
    val lockdownActive: Boolean = false,
    val overrides: Map<String, FeatureValue> = emptyMap(),
    val overlays: List<Overlay> = emptyList(),
    val availability: Map<CapabilityId, AvailabilityStatus> = emptyMap(),
    val installLevels: Set<InstallLevel> = emptySet(),
    val requirements: Map<String, CapabilityRequirement> = emptyMap(),
    val proofs: Set<String> = emptySet(),
    val safetyHolds: Map<String, String> = emptyMap(),
    val nowMs: Long,
) {
    /** The level whose preset applies: Lockdown while a manual lockdown is active. */
    val effectiveLevel: Level get() = if (lockdownActive) Level.LOCKDOWN else level
}
