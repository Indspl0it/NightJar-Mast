package dev.nightjar.mast.store.lock

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.edit
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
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
class DataStoreAppLockSettingsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private suspend fun CoroutineScope.close() = coroutineContext[Job]!!.cancelAndJoin()

    private fun file(): File = File(folder.root, "app_lock.preferences_pb")

    /**
     * Waits at most five seconds of real time. The settings read the file on real threads.
     * A timeout on virtual test time would end the wait at once, before the read is done.
     */
    private suspend fun <T> withRealTimeout(block: suspend CoroutineScope.() -> T): T =
        withContext(Dispatchers.Default) { withTimeout(5_000, block) }

    private suspend fun DataStoreAppLockSettings.awaitDelay(expected: RelockDelay) {
        withRealTimeout { relockDelay.first { it == expected } }
    }

    @Test
    fun freshFileMeansLockOffAndDefaultDelay() = runTest {
        val scope = newScope()
        val settings = DataStoreAppLockSettings.create(scope, ::file)
        assertThat(settings.enabled.first()).isFalse()
        settings.awaitDelay(RelockDelay.DEFAULT)
        scope.close()
    }

    @Test
    fun choicesSurviveRestart() = runTest {
        val first = newScope()
        val settings = DataStoreAppLockSettings.create(first, ::file)
        settings.setEnabled(true)
        settings.setRelockDelay(RelockDelay.FIVE_MINUTES)
        first.close()

        val second = newScope()
        val reopened = DataStoreAppLockSettings.create(second, ::file)
        assertThat(reopened.enabled.first()).isTrue()
        reopened.awaitDelay(RelockDelay.FIVE_MINUTES)
        second.close()
    }

    @Test
    fun corruptFileFailsClosedUntilUserChoosesAgain() = runTest {
        file().writeBytes(byteArrayOf(0x7F, 0x00, 0x13, 0x55, 0x01, 0x02, 0x03))
        val scope = newScope()
        val settings = DataStoreAppLockSettings.create(scope, ::file)
        assertThat(settings.enabled.first()).isTrue()
        settings.setEnabled(false)
        assertThat(settings.enabled.first()).isFalse()
        scope.close()
    }

    @Test
    fun unknownStoredDelayFallsBackToDefault() = runTest {
        val scope = newScope()
        val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = ::file)
        store.edit { it[DataStoreAppLockSettings.DELAY_KEY] = "NEVER" }
        val settings = DataStoreAppLockSettings(store, scope)
        settings.awaitDelay(RelockDelay.DEFAULT)
        scope.close()
    }

    @Test
    fun filesDirCreateUsesFixedFileName() = runTest {
        val scope = newScope()
        val settings = DataStoreAppLockSettings.create(scope, folder.root)
        settings.setEnabled(true)
        assertThat(File(folder.root, DataStoreAppLockSettings.FILE_NAME).exists()).isTrue()
        scope.close()
    }

    @Test
    fun readErrorGivesFailClosedValueThenRealValuesAfterRecovery() = runTest {
        val scope = newScope()
        val failures = AtomicInteger(2)
        val fake = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow {
                if (failures.getAndDecrement() > 0) throw IOException("read failed")
                emit(
                    preferencesOf(
                        DataStoreAppLockSettings.ENABLED_KEY to false,
                        DataStoreAppLockSettings.DELAY_KEY to RelockDelay.FIVE_MINUTES.name,
                    ),
                )
                awaitCancellation()
            }

            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw UnsupportedOperationException()
        }
        val settings = DataStoreAppLockSettings(fake, scope)
        val seen = mutableListOf<Boolean>()
        withRealTimeout {
            settings.enabled.first { value ->
                seen += value
                // No timer reads again: the app asks for it.
                if (value) settings.retry()
                !value
            }
        }
        assertThat(seen.first()).isTrue()
        assertThat(seen.last()).isFalse()
        settings.awaitDelay(RelockDelay.FIVE_MINUTES)
        scope.close()
    }
}
