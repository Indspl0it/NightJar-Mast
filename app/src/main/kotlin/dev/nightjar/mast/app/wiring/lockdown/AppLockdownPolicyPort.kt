package dev.nightjar.mast.app.wiring.lockdown

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.PresetSource
import dev.nightjar.mast.policy.lockdown.session.LockdownPolicyPort
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.model.PresetSet

/**
 * What the Lockdown session reads from the policy engine of the app.
 *
 * - The presets come from the bundled preset file. No valid presets: it throws, so the session
 *   reports "not saved" (start, stop) or "not known" (preview), never an empty change.
 * - The merge inputs are the same inputs as the desired-state merge: level, overrides, trigger
 *   and incident overlays, capabilities. A call never pauses the merge or a change.
 * - The place comes from [placeKey] (the Lockdown place feed). Null, the default, means the place
 *   is not known: a "Here" Lockdown then runs until it is stopped and never ends early by mistake.
 *
 * @param presets The bundled presets.
 * @param inputs The merge inputs of every SIM.
 * @param placeKey The place key of the current location, or null when it is not known.
 */
class AppLockdownPolicyPort(
    private val presets: PresetSource,
    private val inputs: PolicyMergeInputsSource,
    private val placeKey: suspend () -> String? = { null },
) : LockdownPolicyPort {

    override suspend fun presets(): PresetSet =
        presets.presets() ?: throw IllegalStateException("No valid protection level presets are loaded.")

    override suspend fun inputs(sim: SimSlot, nowMs: Long): MergeInputs {
        val all = inputs.inputs()
        val mine = all.filter { it.sim == sim }
        check(mine.size == 1) { "The merge inputs of slot ${sim.index} are not known." }
        return mine.single().copy(nowMs = nowMs)
    }

    override suspend fun currentPlaceKey(): String? = placeKey()
}
