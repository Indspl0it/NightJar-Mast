package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SignalClassDefaultTest {

    @Test
    fun highSeverityDefaultsToStrong() {
        assertThat(defaultSignalClass(RawSeverity.HIGH)).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun lowSeverityDefaultsToMedium() {
        assertThat(defaultSignalClass(RawSeverity.LOW)).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun infoSeverityDefaultsToWeak() {
        assertThat(defaultSignalClass(RawSeverity.INFO)).isEqualTo(SignalClass.WEAK)
    }

    @Test
    fun corroborationIsNeverADefault() {
        val defaults = RawSeverity.entries.map(::defaultSignalClass)
        assertThat(defaults).doesNotContain(SignalClass.CORROBORATION)
    }
}
