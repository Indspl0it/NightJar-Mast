package dev.nightjar.mast.app.wiring.settingsstores

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import dev.nightjar.mast.ui.settings.data.RetentionChoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Test

class SettingsStoresTest {

    private class MemoryPreferences : PreferenceStore {
        val texts = MutableStateFlow<Map<String, String>>(emptyMap())

        override fun <T> get(key: PrefKey<T>): Flow<T> = texts.map { key.read(it[key.name]) }.distinctUntilChanged()

        override suspend fun <T> set(key: PrefKey<T>, value: T) {
            texts.value = texts.value + (key.name to key.codec.encode(value))
        }
    }

    @Test
    fun everyChoiceReadsBackAsItself() {
        for (choice in RetentionChoice.entries) {
            val (raw, rollup) = HistoryRetentionMapping.windowsOf(choice)
            assertThat(raw).isIn(KeepHistoryPrefs.RAW_CHOICES)
            assertThat(rollup).isIn(KeepHistoryPrefs.ROLLUP_CHOICES)
            assertThat(rollup).isAtLeast(raw)
            assertThat(HistoryRetentionMapping.choiceOf(raw, rollup)).isEqualTo(choice)
        }
    }

    @Test
    fun recorderDefaultsReadAsNinetyDays() {
        val choice = HistoryRetentionMapping.choiceOf(KeepHistoryPrefs.DEFAULT_RAW_DAYS, KeepHistoryPrefs.DEFAULT_ROLLUP_DAYS)
        assertThat(choice).isEqualTo(RetentionChoice.QUARTER)
    }

    @Test
    fun valuesThatAreNotChoicesReadAsTheRecorderDoes() {
        assertThat(HistoryRetentionMapping.choiceOf(5, 45)).isEqualTo(RetentionChoice.QUARTER)
        assertThat(HistoryRetentionMapping.choiceOf(14, 180)).isEqualTo(RetentionChoice.QUARTER)
        assertThat(HistoryRetentionMapping.choiceOf(3, 30)).isEqualTo(RetentionChoice.WEEK)
    }

    @Test
    fun retentionWritesTheKeysThatTheRecorderReads() = runTest {
        val preferences = MemoryPreferences()
        val store = KeepHistoryRetentionStore(preferences)
        assertThat(store.retention.first()).isEqualTo(RetentionChoice.QUARTER)

        store.setRetention(RetentionChoice.YEAR)

        assertThat(preferences.get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(30)
        assertThat(preferences.get(KeepHistoryPrefs.ROLLUP_DAYS).first()).isEqualTo(365)
        assertThat(store.retention.first()).isEqualTo(RetentionChoice.YEAR)

        store.setRetention(RetentionChoice.WEEK)
        assertThat(preferences.get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(7)
        assertThat(preferences.get(KeepHistoryPrefs.ROLLUP_DAYS).first()).isEqualTo(30)
        assertThat(store.retention.first()).isEqualTo(RetentionChoice.WEEK)
    }
}
