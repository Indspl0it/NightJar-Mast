package dev.nightjar.mast.ui.settings.notifications

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import dev.nightjar.mast.ui.settings.home.AlertFrequencyChoice
import dev.nightjar.mast.ui.settings.home.MorningSummaryStore
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import dev.nightjar.mast.ui.settings.home.SettingsPrefs
import dev.nightjar.mast.ui.settings.home.ThemeChoice
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsViewModelTest {
    private class MemoryPreferences : NotificationPreferences {
        val state = MutableStateFlow(NotificationPrefs())
        override val prefs: Flow<NotificationPrefs> = state
        override suspend fun setLikelyAttack(on: Boolean) {
            state.value = state.value.copy(likelyAttack = on)
        }
        override suspend fun setWorthALook(mode: WorthALookMode) {
            state.value = state.value.copy(worthALook = mode)
        }
        override suspend fun setBackToNormal(on: Boolean) {
            state.value = state.value.copy(backToNormal = on)
        }
    }

    private class MemorySettings : SettingsPreferences {
        val state = MutableStateFlow(SettingsPrefs())
        override val prefs: Flow<SettingsPrefs> = state
        override suspend fun setFrequency(choice: AlertFrequencyChoice) {
            state.value = state.value.copy(frequency = choice)
        }
        override suspend fun setMaskIdentifiers(on: Boolean) {
            state.value = state.value.copy(maskIdentifiers = on)
        }
        override suspend fun setTheme(choice: ThemeChoice) {
            state.value = state.value.copy(theme = choice)
        }
    }

    private class MemoryMorning(start: Int) : MorningSummaryStore {
        val state = MutableStateFlow(start)
        override val minuteOfDay: Flow<Int> = state
        override suspend fun set(minuteOfDay: Int) {
            state.value = minuteOfDay
        }
    }

    private class MemorySelf : SelfAlertSwitches {
        val state = MutableStateFlow(SelfAlertPrefs())
        override val prefs: Flow<SelfAlertPrefs> = state
        override suspend fun setProtectionChanges(on: Boolean) {
            state.value = state.value.copy(protectionChanges = on)
        }
        override suspend fun setMonitoringProblems(on: Boolean) {
            state.value = state.value.copy(monitoringProblems = on)
        }
    }

    private class Mutes(vararg analyzers: MutedAnalyzer) : MutedAnalyzerSource {
        private val list = MutableStateFlow(analyzers.toList())
        override val muted: Flow<List<MutedAnalyzer>> = list
        override suspend fun unmute(analyzerId: String) {
            list.value = list.value.filterNot { it.analyzerId == analyzerId }
        }
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun likelyAttackAndBackToNormalAreOnByDefault() = runTest {
        NotificationsViewModel(MemoryPreferences(), Optional.empty(), MemorySettings()).uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.loading).isFalse()
            assertThat(state.prefs.likelyAttack).isTrue()
            assertThat(state.prefs.backToNormal).isTrue()
            assertThat(state.prefs.worthALook).isEqualTo(WorthALookMode.SILENT)
            assertThat(state.muted).isEqualTo(MutedList.NotAvailable)
        }
    }

    @Test
    fun eachRowWritesItsStoredPreference() = runTest {
        val preferences = MemoryPreferences()
        val vm = NotificationsViewModel(preferences, Optional.empty(), MemorySettings())
        vm.uiState.test {
            vm.setLikelyAttack(false)
            vm.setWorthALook(WorthALookMode.DIGEST)
            vm.setBackToNormal(false)
            assertThat(expectMostRecentItem().prefs)
                .isEqualTo(NotificationPrefs(likelyAttack = false, worthALook = WorthALookMode.DIGEST, backToNormal = false))
        }
        assertThat(preferences.state.value.worthALook).isEqualTo(WorthALookMode.DIGEST)
    }

    @Test
    fun unmuteRemovesTheAnalyzerFromTheList() = runTest {
        val vm = NotificationsViewModel(
            MemoryPreferences(),
            Optional.of(Mutes(MutedAnalyzer("b", "Beta check", null), MutedAnalyzer("a", "Alpha check", 10L))),
            MemorySettings(),
        )
        vm.uiState.test {
            val before = expectMostRecentItem().muted as MutedList.Known
            assertThat(before.analyzers.map { it.analyzerId }).containsExactly("a", "b").inOrder()

            vm.unmute("a")
            val after = expectMostRecentItem().muted as MutedList.Known
            assertThat(after.analyzers.map { it.analyzerId }).containsExactly("b")
        }
    }

    @Test
    fun withoutAnAlarmStoreTheTimeRowIsHiddenAndSelfSwitchesStayOn() = runTest {
        NotificationsViewModel(MemoryPreferences(), Optional.empty(), MemorySettings()).uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.morningMinute).isNull()
            assertThat(state.selfAlerts).isEqualTo(SelfAlertPrefs())
            assertThat(state.timeSheetOpen).isFalse()
        }
    }

    @Test
    fun frequencyChoiceIsStoredAndShown() = runTest {
        val settings = MemorySettings()
        val vm = NotificationsViewModel(MemoryPreferences(), Optional.empty(), settings)
        vm.uiState.test {
            assertThat(expectMostRecentItem().frequency).isEqualTo(AlertFrequencyChoice.BALANCED)
            vm.setFrequency(AlertFrequencyChoice.FEWER)
            assertThat(expectMostRecentItem().frequency).isEqualTo(AlertFrequencyChoice.FEWER)
        }
        assertThat(settings.state.value.frequency).isEqualTo(AlertFrequencyChoice.FEWER)
    }

    @Test
    fun morningSummaryTimeIsReadAndWrittenThroughTheStore() = runTest {
        val morning = MemoryMorning(8 * 60)
        val vm = NotificationsViewModel(MemoryPreferences(), Optional.empty(), MemorySettings(), Optional.of(morning))
        vm.uiState.test {
            assertThat(expectMostRecentItem().morningMinute).isEqualTo(8 * 60)
            vm.setMorningSummary(6 * 60 + 30)
            assertThat(expectMostRecentItem().morningMinute).isEqualTo(6 * 60 + 30)
        }
        assertThat(morning.state.value).isEqualTo(390)
    }

    @Test
    fun aTimeOutsideOneDayIsNotStored() = runTest {
        val morning = MemoryMorning(480)
        val vm = NotificationsViewModel(MemoryPreferences(), Optional.empty(), MemorySettings(), Optional.of(morning))
        vm.uiState.test {
            expectMostRecentItem()
            vm.setMorningSummary(-1)
            vm.setMorningSummary(24 * 60)
        }
        assertThat(morning.state.value).isEqualTo(480)
    }

    @Test
    fun theTimeSheetOpensOnlyWithAnAlarmStore() = runTest {
        val without = NotificationsViewModel(MemoryPreferences(), Optional.empty(), MemorySettings())
        without.uiState.test {
            without.openTimeSheet()
            assertThat(expectMostRecentItem().timeSheetOpen).isFalse()
        }
        val with = NotificationsViewModel(
            MemoryPreferences(), Optional.empty(), MemorySettings(), Optional.of(MemoryMorning(480)),
        )
        with.uiState.test {
            with.openTimeSheet()
            assertThat(expectMostRecentItem().timeSheetOpen).isTrue()
            with.closeTimeSheet()
            assertThat(expectMostRecentItem().timeSheetOpen).isFalse()
        }
    }

    @Test
    fun selfAlertSwitchesWriteThroughTheirStore() = runTest {
        val self = MemorySelf()
        val vm = NotificationsViewModel(
            MemoryPreferences(), Optional.empty(), MemorySettings(), Optional.empty(), Optional.of(self),
        )
        vm.uiState.test {
            assertThat(expectMostRecentItem().selfAlerts).isEqualTo(SelfAlertPrefs())
            vm.setProtectionChanges(false)
            vm.setMonitoringProblems(false)
            assertThat(expectMostRecentItem().selfAlerts)
                .isEqualTo(SelfAlertPrefs(protectionChanges = false, monitoringProblems = false))
        }
    }

    @Test
    fun channelIdsMatchTheAlertChannels() {
        assertThat(listOf(AlertChannels.LIKELY, AlertChannels.WORTH, AlertChannels.DIGEST, AlertChannels.NORMAL))
            .containsExactly("nj_likely", "nj_worth", "nj_digest", "nj_normal")
    }
}
