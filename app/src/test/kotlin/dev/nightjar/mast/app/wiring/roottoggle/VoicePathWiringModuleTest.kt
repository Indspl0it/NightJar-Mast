package dev.nightjar.mast.app.wiring.roottoggle

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.actions.root_toggle.VoicePathCheck
import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import kotlinx.coroutines.test.runTest
import org.junit.Test

class VoicePathWiringModuleTest {
    /** SIM 0: VoLTE off and no 2G. SIM 1: VoLTE on. */
    private val toggles = object : RootTogglePort {
        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = slot == 1

        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite = ToggleWrite.Done
    }
    private val masks = object : AllowedNetworkTypesPort {
        override suspend fun readUserMask(slot: Int): MaskReading =
            MaskReading.Mask(NetworkTypeBits.REFERENCE_BASELINE and NetworkTypeBits.TWO_G.inv())

        override suspend fun writeUserMask(slot: Int, mask: Long): MaskWriting = MaskWriting.Done
    }
    private val check = VoicePathCheck(toggles, masks)
    private val slots = listOf(SimSlot.DEVICE, SimSlot(0), SimSlot(1))

    @Test
    fun `the VoLTE and the 2G sheets of the SIM warn`() = runTest {
        assertThat(VoicePathWiringModule.warns(check, slots, "volte_vowifi_kill", 0)).isTrue()
        assertThat(VoicePathWiringModule.warns(check, slots, "block_2g", 0)).isTrue()
    }

    @Test
    fun `the sheet of a SIM with VoLTE on does not warn`() = runTest {
        assertThat(VoicePathWiringModule.warns(check, slots, "block_2g", 1)).isFalse()
    }

    @Test
    fun `the sheet of the whole phone warns when any SIM has no voice path`() = runTest {
        assertThat(VoicePathWiringModule.warns(check, slots, "block_2g", null)).isTrue()
    }

    @Test
    fun `another feature never warns`() = runTest {
        assertThat(VoicePathWiringModule.warns(check, slots, "disable_mdt", 0)).isFalse()
    }
}
