package dev.nightjar.mast.ui.design.component.verdict

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.njColorsFor
import org.junit.Test

class MonitoringPillLogicTest {

    @Test
    fun pillDotIsPrimaryForLiveAndText3OtherwiseNeverASeverityHue() {
        listOf(true, false).forEach { dark ->
            val colors = njColorsFor(dark)
            assertThat(colors.pillDot(Monitoring.Live)).isEqualTo(colors.primary)
            listOf(Monitoring.Degraded, Monitoring.Blind, Monitoring.Starting).forEach {
                assertThat(colors.pillDot(it)).isEqualTo(colors.text3)
            }
            Monitoring.entries.forEach {
                assertThat(colors.pillDot(it)).isNotEqualTo(colors.verdictOk)
                assertThat(colors.pillDot(it)).isNotEqualTo(colors.verdictWarn)
                assertThat(colors.pillDot(it)).isNotEqualTo(colors.verdictBad)
            }
        }
    }

    @Test
    fun headerBadgeIconsFollowTheStatusStates() {
        assertThat(HeroState.AllClear.badgeIcon()).isEqualTo("verified_user")
        assertThat(HeroState.WorthALook.badgeIcon()).isEqualTo("shield")
        assertThat(HeroState.LikelyAttack.badgeIcon()).isEqualTo("gpp_maybe")
    }
}
