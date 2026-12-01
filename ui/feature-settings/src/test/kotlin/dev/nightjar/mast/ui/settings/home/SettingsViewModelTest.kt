package dev.nightjar.mast.ui.settings.home

import androidx.compose.runtime.Composable
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.Coverage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import dev.nightjar.mast.ui.settings.data.HistoryStorageSize
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private class MemoryPreferences : SettingsPreferences {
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

    private class Device : SettingsDeviceInfo {
        override val deviceName: String = "Test Phone"
        override val versionName: String = "1.0"
    }

    private class Sheet(override val key: SettingsSheetKey, line: String?) : SettingsSheetContribution {
        override val summary: Flow<String?> = flowOf(line)

        @Composable
        override fun Content(onClose: () -> Unit) = Unit
    }

    private class Health(private val status: HealthStatus) : HealthFeed {
        override fun health(): Flow<HealthStatus> = flowOf(status)
        override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> = emptyFlow()
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    private fun viewModel(
        preferences: SettingsPreferences = MemoryPreferences(),
        health: HealthFeed? = null,
        sheets: Set<SettingsSheetContribution> = emptySet(),
    ) = SettingsViewModel(preferences, Optional.ofNullable(health), sheets, Device())

    @Test
    fun maskIdentifiersIsOnByDefault() = runTest {
        viewModel().uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.loading).isFalse()
            assertThat(state.maskIdentifiers).isTrue()
            assertThat(state.frequency).isEqualTo(AlertFrequencyChoice.BALANCED)
            assertThat(state.theme).isEqualTo(ThemeChoice.SYSTEM)
        }
    }

    @Test
    fun eachControlWritesItsStoredPreference() = runTest {
        val preferences = MemoryPreferences()
        val vm = viewModel(preferences)
        vm.uiState.test {
            vm.setMaskIdentifiers(false)
            vm.setFrequency(AlertFrequencyChoice.FEWER)
            vm.setTheme(ThemeChoice.DARK)
            val state = expectMostRecentItem()
            assertThat(state.maskIdentifiers).isFalse()
            assertThat(state.frequency).isEqualTo(AlertFrequencyChoice.FEWER)
            assertThat(state.alertsPerWeek).isNull()
            assertThat(state.theme).isEqualTo(ThemeChoice.DARK)
        }
        assertThat(preferences.state.value).isEqualTo(
            SettingsPrefs(AlertFrequencyChoice.FEWER, maskIdentifiers = false, theme = ThemeChoice.DARK),
        )
    }

    private class MemoryMonitoring(initial: Boolean = true) : MonitoringSwitch {
        val state = MutableStateFlow(initial)
        override val on: Flow<Boolean> = state
        override suspend fun set(on: Boolean) {
            state.value = on
        }
    }

    @Test
    fun theMonitoringSwitchStopsAndStartsMonitoring() = runTest {
        val monitoring = MemoryMonitoring()
        val vm = SettingsViewModel(
            MemoryPreferences(),
            Optional.empty(),
            emptySet(),
            Device(),
            monitoringSwitch = Optional.of(monitoring),
        )
        vm.uiState.test {
            assertThat(expectMostRecentItem().monitoring).isTrue()
            vm.setMonitoring(false)
            assertThat(expectMostRecentItem().monitoring).isFalse()
            assertThat(monitoring.state.value).isFalse()
            vm.setMonitoring(true)
            assertThat(expectMostRecentItem().monitoring).isTrue()
            assertThat(monitoring.state.value).isTrue()
        }
    }

    @Test
    fun withoutAMonitoringSwitchTheRowIsHiddenAndATapDoesNothing() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            assertThat(expectMostRecentItem().monitoring).isNull()
            vm.setMonitoring(false)
            expectNoEvents()
        }
    }

    @Test
    fun aMonitoringReadErrorShowsTheDefaultOn() = runTest {
        val failing = object : MonitoringSwitch {
            override val on: Flow<Boolean> = kotlinx.coroutines.flow.flow { throw IllegalStateException("disk") }
            override suspend fun set(on: Boolean) = Unit
        }
        val vm = SettingsViewModel(MemoryPreferences(), Optional.empty(), emptySet(), Device(), monitoringSwitch = Optional.of(failing))
        vm.uiState.test {
            assertThat(expectMostRecentItem().monitoring).isTrue()
        }
    }

    @Test
    fun withoutAHealthFeedTheRowSaysNotAvailable() = runTest {
        viewModel().uiState.test {
            assertThat(expectMostRecentItem().health).isEqualTo(HealthSummary.NotAvailable)
        }
    }

    @Test
    fun healthCountsOnlyRestartsOfTheLastSevenDays() = runTest {
        val day = 24L * 60 * 60 * 1000
        val now = 30 * day
        val status = HealthStatus(
            monitoring = MonitoringState.LIVE,
            bridge = SourceState.LIVE,
            modemData = SourceState.LIVE,
            restarts = listOf(ModemRestart(now - 9 * day, 1_000), ModemRestart(now - 2 * day, 1_000)),
            updatedMs = now,
        )
        viewModel(health = Health(status)).uiState.test {
            assertThat(expectMostRecentItem().health).isEqualTo(HealthSummary.Known(MonitoringState.LIVE, 1))
        }
    }

    @Test
    fun aSheetOpensOnlyWhenItIsInTheBuild() = runTest {
        val vm = viewModel(sheets = setOf(Sheet(SettingsSheetKey.HISTORY, "30 days")))
        vm.uiState.test {
            vm.openSheet(SettingsSheetKey.MAP_DATA)
            assertThat(expectMostRecentItem().openSheet).isNull()

            vm.openSheet(SettingsSheetKey.HISTORY)
            val open = expectMostRecentItem()
            assertThat(open.openSheet).isEqualTo(SettingsSheetKey.HISTORY)
            assertThat(open.sheets).containsExactly(SettingsSheetKey.HISTORY, "30 days")

            vm.closeSheet()
            assertThat(expectMostRecentItem().openSheet).isNull()
        }
    }

    private class MemoryMorning(start: Int) : MorningSummaryStore {
        val state = MutableStateFlow(start)
        override val minuteOfDay: Flow<Int> = state
        override suspend fun set(minuteOfDay: Int) {
            state.value = minuteOfDay
        }
    }

    private class FixedResearch(on: Boolean) : ResearchModeReader {
        val state = MutableStateFlow(on)
        override val enabled: Flow<Boolean> = state
    }

    @Test
    fun withoutOptionalSourcesTheirValuesAreNull() = runTest {
        viewModel().uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.morningMinute).isNull()
            assertThat(state.research).isNull()
            assertThat(state.storageBytes).isNull()
            assertThat(state.mutedCount).isNull()
        }
    }

    @Test
    fun morningSummaryTimeComesFromTheStoreAndIsWrittenBack() = runTest {
        val morning = MemoryMorning(8 * 60)
        val vm = SettingsViewModel(
            MemoryPreferences(), Optional.empty(), emptySet(), Device(), morningSummary = Optional.of(morning),
        )
        vm.uiState.test {
            assertThat(expectMostRecentItem().morningMinute).isEqualTo(480)
            vm.setMorningSummary(21 * 60 + 5)
            assertThat(expectMostRecentItem().morningMinute).isEqualTo(1265)
            vm.setMorningSummary(MorningSummaryTime.MINUTES_PER_DAY)
            vm.setMorningSummary(-5)
        }
        assertThat(morning.state.value).isEqualTo(1265)
    }

    @Test
    fun researchStateFollowsTheReader() = runTest {
        val research = FixedResearch(false)
        val vm = SettingsViewModel(
            MemoryPreferences(), Optional.empty(), emptySet(), Device(), researchMode = Optional.of(research),
        )
        vm.uiState.test {
            assertThat(expectMostRecentItem().research).isFalse()
            research.state.value = true
            assertThat(expectMostRecentItem().research).isTrue()
        }
    }

    @Test
    fun storageSizeIsReadAndAnUnreadableSizeIsNull() = runTest {
        val sized = SettingsViewModel(
            MemoryPreferences(), Optional.empty(), emptySet(), Device(),
            storageSize = Optional.of(HistoryStorageSize { 48L * 1024 * 1024 }),
        )
        sized.uiState.test { assertThat(expectMostRecentItem().storageBytes).isEqualTo(48L * 1024 * 1024) }

        val unreadable = SettingsViewModel(
            MemoryPreferences(), Optional.empty(), emptySet(), Device(),
            storageSize = Optional.of(HistoryStorageSize { throw IllegalStateException("no access") }),
        )
        unreadable.uiState.test { assertThat(expectMostRecentItem().storageBytes).isNull() }

        val negative = SettingsViewModel(
            MemoryPreferences(), Optional.empty(), emptySet(), Device(),
            storageSize = Optional.of(HistoryStorageSize { -1L }),
        )
        negative.uiState.test { assertThat(expectMostRecentItem().storageBytes).isNull() }
    }

    @Test
    fun morningSummaryTimeIsFormattedIn24HourTime() {
        assertThat(MorningSummaryTime.format(8 * 60)).isEqualTo("08:00")
        assertThat(MorningSummaryTime.format(0)).isEqualTo("00:00")
        assertThat(MorningSummaryTime.format(23 * 60 + 59)).isEqualTo("23:59")
        assertThat(MorningSummaryTime.minuteOf(24, 0)).isNull()
        assertThat(MorningSummaryTime.minuteOf(7, 60)).isNull()
        assertThat(MorningSummaryTime.minuteOf(7, 30)).isEqualTo(450)
    }
}
