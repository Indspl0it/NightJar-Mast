package dev.nightjar.mast.ui.protect.shield

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test

class ShieldOriginTest {

    @After
    fun clear() {
        ShieldOrigin.take()
    }

    @Test
    fun theScreenThatOpenedTheSheetIsTakenOnceAndThenCleared() {
        ShieldOrigin.opened(ShieldHome.MODEM_RULES)

        assertThat(ShieldOrigin.take()).isEqualTo(ShieldHome.MODEM_RULES)
        assertThat(ShieldOrigin.take()).isNull()
    }

    @Test
    fun withoutARecordedScreenTheSheetHasNoOrigin() {
        assertThat(ShieldOrigin.take()).isNull()
    }

    @Test
    fun theNewestRecordedScreenWins() {
        ShieldOrigin.opened(ShieldHome.ATTACK_RULES)
        ShieldOrigin.opened(ShieldHome.WIFI_RULES)

        assertThat(ShieldOrigin.take()).isEqualTo(ShieldHome.WIFI_RULES)
    }
}
