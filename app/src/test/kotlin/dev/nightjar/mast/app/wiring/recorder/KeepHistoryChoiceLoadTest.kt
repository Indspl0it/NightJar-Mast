package dev.nightjar.mast.app.wiring.recorder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Test

class KeepHistoryChoiceLoadTest {

    private class MemoryPreferences(values: Map<String, String> = emptyMap()) : PreferenceStore {
        val texts = MutableStateFlow(values)

        override fun <T> get(key: PrefKey<T>): Flow<T> = texts.map { key.read(it[key.name]) }.distinctUntilChanged()

        override suspend fun <T> set(key: PrefKey<T>, value: T) {
            texts.value = texts.value + (key.name to key.codec.encode(value))
        }
    }

    private suspend fun saved(raw: Int, rollup: Int): MemoryPreferences = MemoryPreferences().apply {
        set(KeepHistoryPrefs.RAW_DAYS, raw)
        set(KeepHistoryPrefs.ROLLUP_DAYS, rollup)
    }

    @Test
    fun aFreshProcessReadsTheSavedChoiceBeforeTheFirstRun() {
        val prefs = runBlocking { saved(30, 365) }
        val choice = KeepHistoryChoice()
        choice.ensureLoaded(prefs, onMainThread = { false })
        assertThat(choice.loaded).isTrue()
        assertThat(choice.rawDays).isEqualTo(30)
        assertThat(choice.rollupDays).isEqualTo(365)
    }

    @Test
    fun onTheMainThreadItNeverWaitsAndKeepsTheDefaults() {
        val prefs = runBlocking { saved(30, 365) }
        val choice = KeepHistoryChoice()
        choice.ensureLoaded(prefs, onMainThread = { true })
        assertThat(choice.loaded).isFalse()
        assertThat(choice.rawDays).isEqualTo(KeepHistoryPrefs.DEFAULT_RAW_DAYS)
    }

    @Test
    fun aStoreThatNeverAnswersKeepsTheDefaults() {
        val silent = object : PreferenceStore {
            override fun <T> get(key: PrefKey<T>): Flow<T> = flow { kotlinx.coroutines.awaitCancellation() }
            override suspend fun <T> set(key: PrefKey<T>, value: T) = Unit
        }
        val choice = KeepHistoryChoice()
        choice.ensureLoaded(silent, onMainThread = { false }, timeoutMs = 50)
        assertThat(choice.loaded).isFalse()
        assertThat(choice.rollupDays).isEqualTo(KeepHistoryPrefs.DEFAULT_ROLLUP_DAYS)
    }
}
