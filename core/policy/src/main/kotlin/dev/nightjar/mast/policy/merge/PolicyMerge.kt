package dev.nightjar.mast.policy.merge

import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.policy.model.ConditionMatch
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.model.PresetCondition
import dev.nightjar.mast.policy.model.PresetEntry
import dev.nightjar.mast.policy.model.PresetSet

/**
 * The merge of the desired state of one SIM. For each feature, the first layer that decides wins,
 * in this order:
 * 1. Safety: a feature with a safety hold, a missing install level, or a needed capability that does
 *    not work is unavailable, with the reason. A user override to Off still gives Off: off asks for no
 *    new change, and it puts back a change that NightJar made before the feature became unavailable
 *    (for example after an update that dropped the feature for this phone).
 * 2. Active manual lockdown: the Lockdown preset value.
 * 3. User shield override.
 * 4. Trigger overlay: of the active overlays, the one that started last (by ID at the same time).
 * 5. The preset of the level.
 *
 * A preset value with conditions uses its unmet value unless the conditions hold. The merge is a
 * pure function: it reads only [MergeInputs] and the presets, never a clock, and the same inputs
 * always give the same, byte-identical output.
 */
object PolicyMerge {

    /** The resolved features of [inputs], sorted by feature key. */
    fun merge(presets: PresetSet, inputs: MergeInputs): List<ResolvedFeature> {
        val preset = presets.forLevel(inputs.effectiveLevel)
        val overlays = inputs.overlays
            .filter { it.activeFor(inputs.sim, inputs.nowMs) }
            .sortedWith(compareByDescending<Overlay> { it.startMs }.thenByDescending { it.id })
        return presets.keys.map { key ->
            // Every preset names the same keys (PresetSet checks it), so the entry is present.
            val entry = preset.entry(key) ?: return@map ResolvedFeature(key, Resolution.Unavailable("no_preset_entry"), MergeLayer.SAFETY)
            resolve(entry, inputs, overlays)
        }
    }

    /** [merge] as desired state entries, sorted by feature key, computed at [MergeInputs.nowMs]. */
    fun desired(presets: PresetSet, inputs: MergeInputs): List<DesiredStateEntry> =
        merge(presets, inputs).map {
            DesiredStateEntry(inputs.sim, it.key, it.resolution.wire, it.source, inputs.nowMs)
        }

    /**
     * The canonical text of [features]: one line per feature, `key=value;source`, in the given
     * order. Two merges of the same inputs give the same text, byte for byte.
     */
    fun encode(features: List<ResolvedFeature>): String =
        features.joinToString(separator = "\n") { "${it.key}=${it.resolution.wire};${it.source}" }

    private fun resolve(
        entry: PresetEntry,
        inputs: MergeInputs,
        overlays: List<Overlay>,
    ): ResolvedFeature {
        val key = entry.key
        safetyReason(entry, inputs)?.let { reason ->
            if (inputs.overrides[key] == FeatureValue.Off && !inputs.lockdownActive) {
                return ResolvedFeature(key, Resolution.Value(FeatureValue.Off), MergeLayer.OVERRIDE)
            }
            return ResolvedFeature(key, Resolution.Unavailable(reason), MergeLayer.SAFETY)
        }
        if (inputs.lockdownActive) {
            return ResolvedFeature(key, Resolution.Value(presetValue(entry, inputs)), MergeLayer.LOCKDOWN)
        }
        inputs.overrides[key]?.let { return ResolvedFeature(key, Resolution.Value(it), MergeLayer.OVERRIDE) }
        for (overlay in overlays) {
            val value = overlay.values[key] ?: continue
            return ResolvedFeature(key, Resolution.Value(value), MergeLayer.OVERLAY, overlay.id)
        }
        return ResolvedFeature(key, Resolution.Value(presetValue(entry, inputs)), MergeLayer.PRESET)
    }

    /** Why a safety rule holds the feature back, or null when none does. */
    private fun safetyReason(entry: PresetEntry, inputs: MergeInputs): String? {
        inputs.safetyHolds[entry.key]?.let { return "hold:$it" }
        if (entry.minInstallLevel !in inputs.installLevels) return "install_level:${entry.minInstallLevel.name}"
        val requirement = inputs.requirements[entry.key]
        if (requirement != null) {
            val unmet = requirement.firstUnmet { id -> inputs.availability[id]?.let(::works) == true } ?: return null
            val status = inputs.availability[unmet] ?: return "${unmet.value}:unknown"
            return "${unmet.value}:${status.name.lowercase()}"
        }
        // Sorted, so that the first blocking capability is the same on every run.
        for (id in entry.capabilities.sortedBy { it.value }) {
            val status = inputs.availability[id] ?: return "${id.value}:unknown"
            if (!works(status)) return "${id.value}:${status.name.lowercase()}"
        }
        return null
    }

    private fun presetValue(entry: PresetEntry, inputs: MergeInputs): FeatureValue {
        if (entry.conditions.isEmpty()) return entry.value
        val met = when (entry.conditionMatch) {
            ConditionMatch.ALL -> entry.conditions.all { holds(it, inputs) }
            ConditionMatch.ANY -> entry.conditions.any { holds(it, inputs) }
        }
        // The parser and the entry constructor make sure a conditional cell has an unmet value.
        return if (met) entry.value else entry.whenUnmet ?: FeatureValue.Off
    }

    private fun holds(condition: PresetCondition, inputs: MergeInputs): Boolean = when (condition) {
        is PresetCondition.Capability -> inputs.availability[condition.id]?.let(::works) == true
        is PresetCondition.Proof -> condition.key in inputs.proofs
    }

    private fun works(status: AvailabilityStatus): Boolean =
        status == AvailabilityStatus.AVAILABLE || status == AvailabilityStatus.DEGRADED
}
