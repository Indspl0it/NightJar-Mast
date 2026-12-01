package dev.nightjar.mast.policy.merge

import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.model.PresetSet

/** Gives the policy merge inputs of every SIM. The policy engine implements it. */
fun interface PolicyMergeInputsSource {
    /**
     * The current merge inputs of each SIM. It reads only memory and the policy store, so that it
     * returns quickly.
     */
    suspend fun inputs(): List<MergeInputs>
}

/** Gives the presets in use, or null when no valid preset set is loaded. */
fun interface PresetSource {
    fun presets(): PresetSet?
}
