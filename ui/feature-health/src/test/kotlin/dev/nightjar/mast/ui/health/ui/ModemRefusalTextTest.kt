package dev.nightjar.mast.ui.health.ui

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.health.R
import org.junit.Test

class ModemRefusalTextTest {

    @Test
    fun aKnownRequestGetsItsOwnSentence() {
        assertThat(modemRefusalTextRes(listOf("nas_subscription_bind")))
            .containsExactly(R.string.health_modem_refuses_reject_events)
    }

    @Test
    fun theChipsetLogLimitGetsItsOwnSentence() {
        assertThat(modemRefusalTextRes(listOf("chipset_modem_log")))
            .containsExactly(R.string.health_modem_refuses_chipset_log)
    }

    @Test
    fun anUnknownRequestGetsTheGeneralSentenceAndNeverItsKey() {
        val res = modemRefusalTextRes(listOf("some_new_request", "another_one"))
        assertThat(res).containsExactly(R.string.health_modem_refuses_other)
    }

    @Test
    fun noRequestGivesNoText() {
        assertThat(modemRefusalTextRes(emptyList())).isEmpty()
    }

    @Test
    fun theEncryptedLogsLimitAppearsOnlyWhenTheLogsAreEncrypted() {
        assertThat(modemLimitTextRes(true)).containsExactly(R.string.health_modem_limit)
        assertThat(modemLimitTextRes(false)).isEmpty()
    }
}
