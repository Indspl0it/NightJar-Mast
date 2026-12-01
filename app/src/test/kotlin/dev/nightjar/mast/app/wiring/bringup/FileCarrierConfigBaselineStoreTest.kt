package dev.nightjar.mast.app.wiring.bringup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.aosp.carrier.CarrierConfigBaseline
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// Synthetic carrier configurations only: test carrier IDs, made-up keys and hashes.

class FileCarrierConfigBaselineStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun store() = FileCarrierConfigBaselineStore(File(folder.root, "baselines.txt"))

    @Test
    fun savedBaselinesLoadBackTheSame() {
        val slot0 = CarrierConfigBaseline(1, mapOf("a_bool" to "true", "b_int" to "3", "c_string" to "h:0123456789abcdef", "d_absent" to ""))
        val slot1 = CarrierConfigBaseline(null, mapOf("a_bool" to "false"))
        store().save(mapOf(0 to slot0, 1 to slot1))

        assertThat(store().load()).containsExactly(0, slot0, 1, slot1)
    }

    @Test
    fun aMissingFileGivesNoBaseline() {
        assertThat(store().load()).isEmpty()
    }

    @Test
    fun badLinesAndOutOfRangeSlotsAreSkipped() {
        File(folder.root, "baselines.txt").writeText(
            listOf("0|1|a_bool|true", "x|1|b_bool|true", "9|1|c_bool|true", "0|z|d_bool|true", "0|1||true", "0|1|too|many|parts", "garbage").joinToString("\n"),
        )
        assertThat(store().load()).containsExactly(0, CarrierConfigBaseline(1, mapOf("a_bool" to "true")))
    }

    @Test
    fun keysOrValuesWithASeparatorAreNotSavedAndOtherSlotsStay() {
        store().save(mapOf(0 to CarrierConfigBaseline(2, mapOf("ok_bool" to "true", "bad|key" to "1", "bad_value" to "a\nb")), 7 to CarrierConfigBaseline(2, mapOf("x" to "1"))))
        assertThat(store().load()).containsExactly(0, CarrierConfigBaseline(2, mapOf("ok_bool" to "true")))
    }

    @Test
    fun anEmptySaveClearsTheFile() {
        store().save(mapOf(0 to CarrierConfigBaseline(1, mapOf("a_bool" to "true"))))
        store().save(emptyMap())
        assertThat(store().load()).isEmpty()
    }
}
