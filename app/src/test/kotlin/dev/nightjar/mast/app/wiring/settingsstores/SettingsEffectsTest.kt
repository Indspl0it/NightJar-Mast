package dev.nightjar.mast.app.wiring.settingsstores

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.alerts.settings.AlertSettingsStore
import dev.nightjar.mast.ui.settings.home.AlertFrequencyChoice
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import dev.nightjar.mast.ui.settings.home.SettingsPrefs
import dev.nightjar.mast.ui.settings.home.ThemeChoice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsEffectsTest {

    private class Alerts : AlertSettingsStore {
        val state = MutableStateFlow(AlertSettings())
        override val settings: Flow<AlertSettings> = state

        override suspend fun setFrequency(frequency: AlertFrequency) {
            state.value = state.value.copy(frequency = frequency)
        }

        override suspend fun setDigestMinuteOfDay(minuteOfDay: Int) {
            state.value = state.value.copy(digestMinuteOfDay = minuteOfDay)
        }
    }

    private class Prefs(initial: SettingsPrefs) : SettingsPreferences {
        val state = MutableStateFlow(initial)
        override val prefs: Flow<SettingsPrefs> = state
        override suspend fun setFrequency(choice: AlertFrequencyChoice) = Unit
        override suspend fun setMaskIdentifiers(on: Boolean) {
            state.value = state.value.copy(maskIdentifiers = on)
        }
        override suspend fun setTheme(choice: ThemeChoice) = Unit
    }

    @Test
    fun theFrequencyChoiceIsTheAlertPipelineFrequency() = runTest {
        val alerts = Alerts()
        val store = PipelineAlertFrequencyStore(alerts)

        assertThat(store.frequency.first()).isEqualTo(AlertFrequencyChoice.BALANCED)
        store.setFrequency(AlertFrequencyChoice.FEWER)

        assertThat(alerts.state.value.frequency).isEqualTo(AlertFrequency.FEWER)
        assertThat(store.frequency.first()).isEqualTo(AlertFrequencyChoice.FEWER)
        for (choice in AlertFrequencyChoice.entries) {
            assertThat(PipelineAlertFrequencyStore.choiceOf(PipelineAlertFrequencyStore.frequencyOf(choice))).isEqualTo(choice)
        }
    }

    @Test
    fun theMaskSwitchReachesTheLoggerAtStartAndOnEveryChange() = runTest {
        val prefs = Prefs(SettingsPrefs(maskIdentifiers = false))
        val applied = mutableListOf<Boolean>()
        LogMaskingTask({ prefs }, backgroundScope) { applied += it }.start()
        runCurrent()
        assertThat(applied).containsExactly(false)

        prefs.setMaskIdentifiers(true)
        runCurrent()

        assertThat(applied).containsExactly(false, true).inOrder()
    }

    @Test
    fun aPreferenceReadErrorKeepsMaskingOn() = runTest {
        val broken = object : SettingsPreferences {
            override val prefs: Flow<SettingsPrefs> = flow { throw IllegalStateException("unreadable") }
            override suspend fun setFrequency(choice: AlertFrequencyChoice) = Unit
            override suspend fun setMaskIdentifiers(on: Boolean) = Unit
            override suspend fun setTheme(choice: ThemeChoice) = Unit
        }
        val applied = mutableListOf<Boolean>()
        LogMaskingTask({ broken }, backgroundScope) { applied += it }.start()
        runCurrent()

        assertThat(applied).containsExactly(true)
    }

    @Test
    fun theThemeChoiceDecidesTheColours() {
        assertThat(themeIsDark(ThemeChoice.DARK, systemDark = false)).isTrue()
        assertThat(themeIsDark(ThemeChoice.LIGHT, systemDark = true)).isFalse()
        assertThat(themeIsDark(ThemeChoice.SYSTEM, systemDark = true)).isTrue()
        assertThat(themeIsDark(ThemeChoice.SYSTEM, systemDark = false)).isFalse()
        assertThat(themeIsDark(null, systemDark = false)).isFalse()
    }
}
