package dev.nightjar.mast.app.wiring.policy2

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import kotlinx.coroutines.CancellationException

/**
 * Adds layers to the policy merge inputs that the base assembler cannot fill. The policy engine
 * wiring wraps its merge inputs with the bound layer, when one is bound.
 */
fun interface PolicyMergeLayer {
    /** The merge inputs of [base] with this layer added. */
    fun over(base: PolicyMergeInputsSource): PolicyMergeInputsSource
}

/**
 * Puts the user shield overrides and the active trigger overlays into the merge inputs of each SIM.
 *
 * - Overrides: the overrides of the device-wide slot (features that are not per SIM) and then the
 *   overrides of the SIM itself. The SIM entry wins for the same feature. Overrides that the base
 *   already has stay under them.
 * - Overlays: the effective overlays at the merge time of the inputs. The merge itself skips an
 *   overlay of another SIM or outside its time.
 * - When the stored overrides cannot be read, the overrides in memory apply (none after a fresh
 *   start), so the level preset decides. That never turns a protection on that the user did not ask
 *   for, and a lockdown still wins in the merge.
 *
 * @param store The shield override store.
 * @param overlaysAt The effective trigger overlays at a wall-clock time.
 */
class ShieldTriggerMergeLayer(
    private val store: ShieldOverrideStore,
    private val overlaysAt: (Long) -> List<Overlay>,
) : PolicyMergeLayer {

    override fun over(base: PolicyMergeInputsSource): PolicyMergeInputsSource =
        PolicyMergeInputsSource { layered(base) }

    private suspend fun layered(base: PolicyMergeInputsSource): List<MergeInputs> {
        val inputs = base.inputs()
        loadOverrides()
        return inputs.map { input ->
            input.copy(
                overrides = input.overrides + overridesFor(input.sim),
                overlays = input.overlays + overlays(input.nowMs),
            )
        }
    }

    /** The overrides that apply to [sim]: the device-wide ones, then the SIM's own ones. */
    fun overridesFor(sim: SimSlot): Map<String, FeatureValue> =
        if (sim == SimSlot.DEVICE) store.forSim(sim) else store.forSim(SimSlot.DEVICE) + store.forSim(sim)

    private fun overlays(nowMs: Long): List<Overlay> = try {
        overlaysAt(nowMs)
    } catch (e: IllegalStateException) {
        NjLog.w(TAG, "The trigger overlays cannot be read; the merge uses none.", e)
        emptyList()
    }

    private suspend fun loadOverrides() {
        try {
            store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The shield overrides cannot be loaded; the overrides in memory apply.", e)
        }
    }

    private companion object {
        const val TAG: String = "NjPolicyLayers"
    }
}
