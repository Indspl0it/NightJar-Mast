package dev.nightjar.mast.enforcement.actions.root_toggle

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import kotlinx.coroutines.test.runTest
import org.junit.Test

class VoicePathCheckTest {
    private class Toggles : RootTogglePort {
        val values = HashMap<Pair<RootToggle, Int?>, Boolean>()

        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = values[toggle to slot]

        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite = ToggleWrite.Done
    }

    private class Masks : AllowedNetworkTypesPort {
        val masks = HashMap<Int, MaskReading>()

        override suspend fun readUserMask(slot: Int): MaskReading = masks[slot] ?: MaskReading.Unavailable("none")

        override suspend fun writeUserMask(slot: Int, mask: Long): MaskWriting = MaskWriting.Done
    }

    private val toggles = Toggles()
    private val masks = Masks()
    private val check = VoicePathCheck(toggles, masks)
    private val all = NetworkTypeBits.REFERENCE_BASELINE
    private val no2g = all and NetworkTypeBits.TWO_G.inv()

    private fun set(volte: Boolean?, mask: Long?, slot: Int = 0) {
        volte?.let { toggles.values[RootToggle.IMS_VOLTE to slot] = it }
        mask?.let { masks.masks[slot] = MaskReading.Mask(it) }
    }

    @Test
    fun `VoLTE off and 2G blocked is a warning`() = runTest {
        set(volte = false, mask = no2g)

        assertThat(check.noVoicePath(0)).isTrue()
    }

    @Test
    fun `VoLTE on gives no warning`() = runTest {
        set(volte = true, mask = no2g)

        assertThat(check.noVoicePath(0)).isFalse()
    }

    @Test
    fun `2G allowed gives no warning`() = runTest {
        set(volte = false, mask = all)

        assertThat(check.noVoicePath(0)).isFalse()
    }

    @Test
    fun `a setting that cannot be read gives no warning`() = runTest {
        set(volte = null, mask = no2g)
        assertThat(check.noVoicePath(0)).isFalse()

        set(volte = false, mask = null, slot = 1)
        assertThat(check.noVoicePath(1)).isFalse()
    }

    @Test
    fun `each SIM is checked on its own`() = runTest {
        set(volte = false, mask = no2g, slot = 0)
        set(volte = true, mask = no2g, slot = 1)

        assertThat(check.noVoicePath(0)).isTrue()
        assertThat(check.noVoicePath(1)).isFalse()
    }
}
