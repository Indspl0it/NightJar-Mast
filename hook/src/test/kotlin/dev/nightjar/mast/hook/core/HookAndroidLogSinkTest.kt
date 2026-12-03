package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class HookAndroidLogSinkTest {
    @Test
    fun longDigitRunsKeepOnlyTheirLastFourDigits() {
        assertThat(HookAndroidLogSink.masked("imsi 001010000000001 uid=10234 slot=0"))
            .isEqualTo("imsi ***********0001 uid=10234 slot=0")
    }

    @Test
    fun shortRunsAndTextStayAsTheyAre() {
        assertThat(HookAndroidLogSink.masked("blocked wfc slot=1 value=true")).isEqualTo("blocked wfc slot=1 value=true")
    }
}
