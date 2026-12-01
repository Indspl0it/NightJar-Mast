package dev.nightjar.mast.store.prefs

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

// Robolectric, not a plain JVM test: DataStore replaces its file with an atomic move only when
// Build.VERSION.SDK_INT is 26 or more. The plain unit-test android.jar reports 0, so DataStore
// falls back to File.renameTo, which cannot replace an existing file on Windows ("Unable to
// rename ... .tmp"). Robolectric reports the real SDK level, as a device does.
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ResearchModeStateTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var wallMillis = 1_700_000_000_000L

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private suspend fun CoroutineScope.close() = coroutineContext[Job]!!.cancelAndJoin()

    private fun file(): File = File(folder.root, ResearchModeState.FILE_NAME)

    /**
     * Waits at most five seconds of real time. The store and the lock manager work on real threads.
     * A timeout on virtual test time would end the wait at once, before their work is done.
     */
    private suspend fun <T> withRealTimeout(block: suspend CoroutineScope.() -> T): T =
        withContext(Dispatchers.Default) { withTimeout(5_000, block) }

    private fun open(scope: CoroutineScope): ResearchModeState =
        ResearchModeState.create(scope, { wallMillis }, folder.root)

    private suspend fun ResearchModeState.await(expected: ResearchMode) {
        withRealTimeout { state.first { it == expected } }
    }

    @Test
    fun freshFileMeansResearchModeOff() = runTest {
        val scope = newScope()
        val mode = open(scope)
        mode.await(ResearchMode.OFF)
        assertThat(mode.state.value.on).isFalse()
        assertThat(mode.state.value.sinceMs).isNull()
        scope.close()
    }

    @Test
    fun enableStoresFlagAndTime() = runTest {
        val scope = newScope()
        val mode = open(scope)
        assertThat(mode.enable()).isTrue()
        mode.await(ResearchMode(on = true, sinceMs = 1_700_000_000_000L))
        scope.close()
    }

    @Test
    fun enableWhenAlreadyOnKeepsTime() = runTest {
        val scope = newScope()
        val mode = open(scope)
        assertThat(mode.enable()).isTrue()
        val first = withRealTimeout { mode.state.first { it.on } }
        wallMillis += 60_000L
        assertThat(mode.enable()).isTrue()
        assertThat(mode.state.value).isEqualTo(first)
        scope.close()
    }

    @Test
    fun disableClearsTime() = runTest {
        val scope = newScope()
        val mode = open(scope)
        assertThat(mode.enable()).isTrue()
        assertThat(mode.disable()).isTrue()
        mode.await(ResearchMode.OFF)
        scope.close()
    }

    @Test
    fun disableWhenAlreadyOffIsHarmless() = runTest {
        val scope = newScope()
        val mode = open(scope)
        assertThat(mode.disable()).isTrue()
        mode.await(ResearchMode.OFF)
        scope.close()
    }

    @Test
    fun aRestartStartsWithResearchModeOff() = runTest {
        val first = newScope()
        val mode = open(first)
        assertThat(mode.enable()).isTrue()
        mode.await(ResearchMode(on = true, sinceMs = 1_700_000_000_000L))
        first.close()

        val second = newScope()
        val reopened = open(second)
        reopened.await(ResearchMode.OFF)
        second.close()
    }

    @Test
    fun corruptFileMeansOffAndCanBeEnabledAgain() = runTest {
        file().writeBytes(byteArrayOf(0x7F, 0x00, 0x13, 0x55, 0x01, 0x02, 0x03))
        val scope = newScope()
        val mode = open(scope)
        mode.await(ResearchMode.OFF)
        assertThat(mode.enable()).isTrue()
        mode.await(ResearchMode(on = true, sinceMs = 1_700_000_000_000L))
        scope.close()
    }

    @Test
    fun storedOnWithoutValidTimeMeansOff() = runTest {
        val scope = newScope()
        val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = ::file)
        store.edit { it[ResearchModeState.ON_KEY] = true }
        val mode = ResearchModeState(store, { wallMillis }, scope)
        mode.await(ResearchMode.OFF)

        store.edit { it[ResearchModeState.SINCE_KEY] = -5L }
        assertThat(ResearchModeState.parse(store.data.first())).isEqualTo(ResearchMode.OFF)
        scope.close()
    }

    @Test
    fun negativeWallClockCannotEnable() = runTest {
        val scope = newScope()
        val mode = open(scope)
        wallMillis = -1L
        assertThat(mode.enable()).isFalse()
        assertThat(mode.state.value).isEqualTo(ResearchMode.OFF)
        scope.close()
    }

    @Test
    fun stateEmitsOffThenOnThenOff() = runTest {
        val scope = newScope()
        val mode = open(scope)
        mode.await(ResearchMode.OFF)
        mode.state.test {
            assertThat(awaitItem()).isEqualTo(ResearchMode.OFF)
            assertThat(mode.enable()).isTrue()
            assertThat(awaitItem()).isEqualTo(ResearchMode(on = true, sinceMs = 1_700_000_000_000L))
            assertThat(mode.disable()).isTrue()
            assertThat(awaitItem()).isEqualTo(ResearchMode.OFF)
            cancelAndIgnoreRemainingEvents()
        }
        scope.close()
    }

    @Test
    fun readErrorGivesOffThenAnEventToRetryPicksUpStoredOn() = runTest {
        var calls = 0
        val failingOnce = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow {
                if (calls++ == 0) throw IOException("read failed")
                emit(
                    preferencesOf(
                        ResearchModeState.ON_KEY to true,
                        ResearchModeState.SINCE_KEY to 42L,
                    ),
                )
            }

            override suspend fun updateData(
                transform: suspend (t: Preferences) -> Preferences,
            ): Preferences = transform(preferencesOf())
        }
        val mode = ResearchModeState(failingOnce, { wallMillis }, backgroundScope)
        runCurrent()
        assertThat(mode.state.value).isEqualTo(ResearchMode.OFF)
        assertThat(calls).isEqualTo(1)

        // No timer reads again: only an event does.
        advanceTimeBy(60 * 60 * 1_000L)
        runCurrent()
        assertThat(calls).isEqualTo(1)
        assertThat(mode.state.value).isEqualTo(ResearchMode.OFF)

        mode.retry()
        runCurrent()
        assertThat(calls).isEqualTo(2)
        assertThat(mode.state.value).isEqualTo(ResearchMode(on = true, sinceMs = 42L))
    }
}
