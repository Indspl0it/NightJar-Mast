package dev.nightjar.mast.app.wiring.oem

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.power.ReplacedValue
import dev.nightjar.mast.dal.registry.profile.OemValue
import org.junit.Test

class OplusPowerModuleTest {

    private val values = OemValue.Ids(mapOf("oguard_optimize_value" to 1L, "oguard_background_value" to 2L))

    @Test
    fun anOplusProfileWithTheItemGivesTheExemption() {
        val exemption = OplusPowerModule.exemptionOf("oplus", mapOf("oplus" to mapOf("background_exemption" to values)))

        assertThat(exemption?.optimizeValue).isEqualTo(1)
        assertThat(exemption?.backgroundValue).isEqualTo(2)
    }

    @Test
    fun anotherOemOrAProfileWithoutTheItemGivesNothing() {
        val oem = mapOf("oplus" to mapOf("background_exemption" to values))
        assertThat(OplusPowerModule.exemptionOf(null, oem)).isNull()
        assertThat(OplusPowerModule.exemptionOf("other", oem)).isNull()
        assertThat(OplusPowerModule.exemptionOf("oplus", null)).isNull()
        assertThat(OplusPowerModule.exemptionOf("oplus", mapOf("oplus" to emptyMap<String, OemValue>()))).isNull()
        val texts = mapOf("oplus" to mapOf("background_exemption" to OemValue.Texts(listOf("1"))))
        assertThat(OplusPowerModule.exemptionOf("oplus", texts)).isNull()
    }

    @Test
    fun theStepGivesNoScriptWithoutAnExemption() {
        assertThat(ProfileBackgroundExemptionStep { null }.script("dev.nightjar.mast")).isNull()
        val oem = mapOf("oplus" to mapOf("background_exemption" to values))
        val step = ProfileBackgroundExemptionStep { OplusPowerModule.exemptionOf("oplus", oem) }
        assertThat(step.script("dev.nightjar.mast")).contains("oplus_freezer=")
    }

    @Test
    fun theStepGivesTheReplacedValueForTheMirror() {
        val step = ProfileBackgroundExemptionStep { null }

        assertThat(step.replacedValue("dev.nightjar.mast", mapOf("oplus_freezer_prior" to "3_0")))
            .isEqualTo(ReplacedValue("oplus_freezer", "3_0"))
        assertThat(step.replacedValue("dev.nightjar.mast", mapOf("oplus_freezer" to "kept"))).isNull()
    }
}
