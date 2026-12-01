package dev.nightjar.mast.enforcement.actions.root_toggle

import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle

/**
 * Tells whether a SIM may have no way to place a voice call: VoLTE is off and 2G is blocked. Where
 * the carrier has no 3G (a carrier that shut it down), the phone then has neither VoLTE nor a
 * circuit-switched fallback. The check only informs: no feature is stopped by it.
 *
 * It reads the phone. A setting that cannot be read counts as "no warning", so an unknown state
 * never shows a false alarm.
 */
class VoicePathCheck(
    private val toggles: RootTogglePort,
    private val masks: AllowedNetworkTypesPort,
) {
    /** True when VoLTE is off and 2G is blocked on the SIM at [slot]. */
    suspend fun noVoicePath(slot: Int): Boolean {
        val volte = toggles.read(RootToggle.IMS_VOLTE, slot) ?: return false
        if (volte) return false
        val mask = (masks.readUserMask(slot) as? MaskReading.Mask)?.bits ?: return false
        return mask and NetworkTypeBits.TWO_G == 0L
    }
}
