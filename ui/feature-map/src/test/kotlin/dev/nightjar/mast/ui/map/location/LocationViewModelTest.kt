package dev.nightjar.mast.ui.map.location

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.map.vm.MapClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class LocationViewModelTest {

    private class FakeSource(var granted: Boolean, private val last: LocationFix? = null) : LocationSource {
        val flow = MutableSharedFlow<LocationFix>()

        override fun hasPermission(): Boolean = granted

        override fun lastFix(): LocationFix? = last

        override fun fixes(): Flow<LocationFix> = flow

        val searching = MutableSharedFlow<Boolean>()

        override fun searching(): Flow<Boolean> = searching
    }

    private val clock = object : MapClock {
        override fun nowMillis(): Long = 100_000L

        override fun zone(): ZoneId = ZoneOffset.UTC
    }

    // An open-ocean point, never a real city.
    private val fix = LocationFix(-30.0, -20.0, 8.0, 90.0, 99_000L)

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `without permission the state says so`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        LocationViewModel(FakeSource(granted = false), clock).uiState.test {
            assertThat(awaitItem()).isEqualTo(LocationUiState.NoPermission)
        }
    }

    @Test
    fun `a fix arrives, and while the receiver searches without one the wait is long with the last fix`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val old = fix.copy(timeMillis = 40_000L)
        val source = FakeSource(granted = true, last = old)
        val vm = LocationViewModel(source, clock)
        vm.uiState.test {
            assertThat(awaitItem()).isEqualTo(LocationUiState.NoPermission)
            runCurrent()
            assertThat(awaitItem()).isEqualTo(LocationUiState.Waiting(old, longWait = false, mode = CameraMode.FREE))
            source.searching.emit(true)
            assertThat(awaitItem()).isEqualTo(LocationUiState.Waiting(old, longWait = true, mode = CameraMode.FREE))
            assertThat(vm.ageMillis(old)).isEqualTo(60_000L)
            source.flow.emit(fix)
            assertThat(awaitItem()).isEqualTo(LocationUiState.Fixed(fix, CameraMode.FREE))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `no time passes into a long wait without a satellite status`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val source = FakeSource(granted = true)
        LocationViewModel(source, clock).uiState.test {
            skipItems(1)
            runCurrent()
            assertThat(awaitItem()).isEqualTo(LocationUiState.Waiting(null, longWait = false, mode = CameraMode.FREE))
            testScheduler.advanceTimeBy(10 * 60_000L)
            runCurrent()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the first tap centres, the second follows, a pan frees the camera`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val source = FakeSource(granted = true)
        val vm = LocationViewModel(source, clock)
        vm.uiState.test {
            skipItems(1)
            runCurrent()
            skipItems(1)
            source.flow.emit(fix)
            assertThat(awaitItem()).isEqualTo(LocationUiState.Fixed(fix, CameraMode.FREE))
            vm.onCentreTap()
            assertThat(awaitItem()).isEqualTo(LocationUiState.Fixed(fix, CameraMode.CENTRED))
            vm.onCentreTap()
            assertThat(awaitItem()).isEqualTo(LocationUiState.Fixed(fix, CameraMode.FOLLOW))
            vm.onUserPan()
            assertThat(awaitItem()).isEqualTo(LocationUiState.Fixed(fix, CameraMode.FREE))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `distance between two points is the great-circle distance`() {
        // One degree of latitude is about 111.2 km.
        assertThat(distanceMetres(0.0, 0.0, 1.0, 0.0)).isWithin(200.0).of(111_195.0)
        assertThat(distanceMetres(-30.0, -20.0, -30.0, -20.0)).isEqualTo(0.0)
    }
}
