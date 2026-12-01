package dev.nightjar.mast.ui.settings.applock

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
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class AppLockSheetViewModelTest {

    private class MemoryLock(var confirm: Boolean = true) : AppLockControl {
        val on = MutableStateFlow(false)
        val delayState = MutableStateFlow(AppLockDelay.ONE_MINUTE)
        override val enabled: Flow<Boolean> = on
        override val relockDelay: Flow<AppLockDelay> = delayState
        override suspend fun enable() {
            on.value = true
        }
        override suspend fun disable(): Boolean {
            if (confirm) on.value = false
            return confirm
        }
        override suspend fun setRelockDelay(delay: AppLockDelay) {
            delayState.value = delay
        }
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun theSwitchTurnsTheLockOnAndOff() = runTest {
        val lock = MemoryLock()
        val vm = AppLockSheetViewModel(Optional.of(lock))
        vm.uiState.test {
            assertThat(expectMostRecentItem().enabled).isFalse()
            vm.setEnabled(true)
            assertThat(expectMostRecentItem().enabled).isTrue()
            vm.setDelay(AppLockDelay.FIVE_MINUTES)
            assertThat(expectMostRecentItem().delay).isEqualTo(AppLockDelay.FIVE_MINUTES)
            vm.setEnabled(false)
            val off = expectMostRecentItem()
            assertThat(off.enabled).isFalse()
            assertThat(off.offRefused).isFalse()
        }
        assertThat(lock.delayState.value).isEqualTo(AppLockDelay.FIVE_MINUTES)
    }

    @Test
    fun anUnconfirmedTurnOffKeepsTheLockOnAndSaysSo() = runTest {
        val lock = MemoryLock(confirm = false)
        lock.on.value = true
        val vm = AppLockSheetViewModel(Optional.of(lock))
        vm.uiState.test {
            vm.setEnabled(false)
            val state = expectMostRecentItem()
            assertThat(state.enabled).isTrue()
            assertThat(state.offRefused).isTrue()
            assertThat(state.busy).isFalse()
        }
    }

    @Test
    fun withoutALockNothingChanges() = runTest {
        val vm = AppLockSheetViewModel(Optional.empty())
        vm.uiState.test {
            vm.setEnabled(true)
            val state = expectMostRecentItem()
            assertThat(state.loading).isFalse()
            assertThat(state.enabled).isFalse()
        }
    }

    @Test
    fun theRowSummaryNamesTheDelay() {
        assertThat(AppLockSheetContribution.summaryOf(false, AppLockDelay.AT_ONCE))
            .isEqualTo(dev.nightjar.mast.ui.settings.R.string.settings_app_lock_off)
        assertThat(AppLockSheetContribution.summaryOf(true, AppLockDelay.FIVE_MINUTES))
            .isEqualTo(dev.nightjar.mast.ui.settings.R.string.settings_app_lock_on_five_minutes)
    }
}
