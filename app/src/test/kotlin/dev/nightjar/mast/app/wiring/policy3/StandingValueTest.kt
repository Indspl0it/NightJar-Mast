package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.radioactions.CellAvoidWiringModule
import dev.nightjar.mast.app.wiring.radioactions.RadioKillSwitchWiringModule
import org.junit.Test

class StandingValueTest {
    @Test
    fun `suggest and auto values stand as off and other values stay`() {
        assertThat(standingValue("suggest")).isEqualTo("off")
        assertThat(standingValue("auto:likely_attack")).isEqualTo("off")
        assertThat(standingValue("auto:worth_a_look")).isEqualTo("off")
        assertThat(standingValue("on")).isEqualTo("on")
        assertThat(standingValue("mode:detect")).isEqualTo("mode:detect")
    }

    @Test
    fun `the incident-driven features encode their preset values`() {
        val encodings = listOf(
            CellAvoidWiringModule.avoidSuspectCellEncoding(),
            RadioKillSwitchWiringModule.radioKillSwitchEncoding(),
        )
        for (encoding in encodings) {
            assertThat(encoding.encode("suggest")).isEqualTo(encoding.encode("off"))
            assertThat(encoding.encode("auto:likely_attack")).isEqualTo(encoding.encode("off"))
            assertThat(encoding.encode("on")).isNotNull()
        }
    }
}
