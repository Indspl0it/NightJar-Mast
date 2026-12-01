package dev.nightjar.mast.ui.settings.home

import android.content.Context
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Optional

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedSettingsPreferencesTest {
    private lateinit var context: Context

    @Before
    fun clear() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SharedSettingsPreferences.FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun maskIdentifiersIsOnWhenNothingIsStored() = runTest {
        val store = SharedSettingsPreferences(context, StandardTestDispatcher(testScheduler))

        val prefs = store.prefs.first()

        assertThat(prefs.maskIdentifiers).isTrue()
        assertThat(prefs.frequency).isEqualTo(AlertFrequencyChoice.BALANCED)
        assertThat(prefs.theme).isEqualTo(ThemeChoice.SYSTEM)
    }

    @Test
    fun aChangeIsStoredInTheFileThatOtherPartsRead() = runTest {
        val store = SharedSettingsPreferences(context, StandardTestDispatcher(testScheduler))

        store.setMaskIdentifiers(false)
        store.setFrequency(AlertFrequencyChoice.MORE)
        store.setTheme(ThemeChoice.LIGHT)

        val file = context.getSharedPreferences(SharedSettingsPreferences.FILE, Context.MODE_PRIVATE)
        assertThat(file.getBoolean(SharedSettingsPreferences.KEY_MASK_IDENTIFIERS, true)).isFalse()
        assertThat(file.getString(SharedSettingsPreferences.KEY_ALERT_FREQUENCY, null)).isEqualTo("more")
        assertThat(file.getString(SharedSettingsPreferences.KEY_THEME, null)).isEqualTo("light")
        val reread = SharedSettingsPreferences(context, StandardTestDispatcher(testScheduler)).prefs.first()
        assertThat(reread).isEqualTo(SettingsPrefs(AlertFrequencyChoice.MORE, maskIdentifiers = false, ThemeChoice.LIGHT))
    }

    @Test
    fun anUnknownStoredValueGivesTheDefault() = runTest {
        context.getSharedPreferences(SharedSettingsPreferences.FILE, Context.MODE_PRIVATE).edit()
            .putString(SharedSettingsPreferences.KEY_ALERT_FREQUENCY, "loud")
            .putString(SharedSettingsPreferences.KEY_THEME, "neon")
            .commit()

        val prefs = SharedSettingsPreferences(context, StandardTestDispatcher(testScheduler)).prefs.first()

        assertThat(prefs.frequency).isEqualTo(AlertFrequencyChoice.BALANCED)
        assertThat(prefs.theme).isEqualTo(ThemeChoice.SYSTEM)
    }

    private class PipelineFrequency(initial: AlertFrequencyChoice) : AlertFrequencyStore {
        val value = MutableStateFlow(initial)
        var fail = false
        override val frequency: Flow<AlertFrequencyChoice> = value

        override suspend fun setFrequency(choice: AlertFrequencyChoice) {
            check(!fail) { "write failed" }
            value.value = choice
        }
    }

    @Test
    fun withAPipelineStoreTheFrequencyIsThePipelineValue() = runTest {
        val pipeline = PipelineFrequency(AlertFrequencyChoice.FEWER)
        val store = SharedSettingsPreferences(context, StandardTestDispatcher(testScheduler), Optional.of(pipeline))

        assertThat(store.prefs.first().frequency).isEqualTo(AlertFrequencyChoice.FEWER)

        store.setFrequency(AlertFrequencyChoice.MORE)

        assertThat(pipeline.value.value).isEqualTo(AlertFrequencyChoice.MORE)
        assertThat(store.prefs.first().frequency).isEqualTo(AlertFrequencyChoice.MORE)
        // The local file is not used for the frequency while the pipeline store is bound.
        val file = context.getSharedPreferences(SharedSettingsPreferences.FILE, Context.MODE_PRIVATE)
        assertThat(file.getString(SharedSettingsPreferences.KEY_ALERT_FREQUENCY, null)).isNull()
    }

    @Test
    fun aFailedPipelineWriteKeepsTheOldValue() = runTest {
        val pipeline = PipelineFrequency(AlertFrequencyChoice.BALANCED).apply { fail = true }
        val store = SharedSettingsPreferences(context, StandardTestDispatcher(testScheduler), Optional.of(pipeline))

        store.setFrequency(AlertFrequencyChoice.MORE)

        assertThat(store.prefs.first().frequency).isEqualTo(AlertFrequencyChoice.BALANCED)
    }
}
