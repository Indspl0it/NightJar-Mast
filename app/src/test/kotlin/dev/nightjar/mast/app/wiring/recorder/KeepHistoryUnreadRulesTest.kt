package dev.nightjar.mast.app.wiring.recorder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The retention job never deletes recorder rows with Keep history defaults that were not read. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeepHistoryUnreadRulesTest {

    private class MemoryPreferences(values: Map<String, String> = emptyMap()) : PreferenceStore {
        val texts = MutableStateFlow(values)

        override fun <T> get(key: PrefKey<T>): Flow<T> = texts.map { key.read(it[key.name]) }.distinctUntilChanged()

        override suspend fun <T> set(key: PrefKey<T>, value: T) {
            texts.value = texts.value + (key.name to key.codec.encode(value))
        }
    }

    /** A preference store that never answers: a slow or stuck settings file. */
    private object SilentPreferences : PreferenceStore {
        override fun <T> get(key: PrefKey<T>): Flow<T> = flow { awaitCancellation() }
        override suspend fun <T> set(key: PrefKey<T>, value: T) = Unit
    }

    @Test
    fun aSlowPreferenceStoreGivesNoRuleAndSoNoDeletion() {
        val choice = KeepHistoryChoice()

        choice.ensureLoaded(SilentPreferences, onMainThread = { false }, timeoutMs = 50)

        assertThat(choice.loaded).isFalse()
        assertThat(choice.rules()).isEmpty()
    }

    @Test
    fun onTheMainThreadTheUnreadSettingsGiveNoRule() {
        val choice = KeepHistoryChoice()

        choice.ensureLoaded(MemoryPreferences(), onMainThread = { true })

        assertThat(choice.rules()).isEmpty()
    }

    @Test
    fun theNextRunAfterTheSettingsWereReadGetsTheRules() = runTest {
        val prefs = MemoryPreferences()
        prefs.set(KeepHistoryPrefs.RAW_DAYS, 30)
        val choice = KeepHistoryChoice()
        choice.ensureLoaded(SilentPreferences, onMainThread = { false }, timeoutMs = 50)
        assertThat(choice.rules()).isEmpty()

        choice.ensureLoaded(prefs, onMainThread = { false })

        assertThat(choice.loaded).isTrue()
        assertThat(choice.rules().first { it.table == "events" }.window.inWholeDays).isEqualTo(30L)
    }

    @Test
    fun savedDefaultsThatWereReadGiveTheDefaultRules() {
        val choice = KeepHistoryChoice()

        choice.ensureLoaded(MemoryPreferences(), onMainThread = { false })

        assertThat(choice.loaded).isTrue()
        assertThat(choice.rules().first { it.table == "events" }.window.inWholeDays)
            .isEqualTo(KeepHistoryPrefs.DEFAULT_RAW_DAYS.toLong())
    }

    @Test
    fun followGivesRulesOnlyAfterBothSettingsArrived() = runTest {
        val rawReady = CompletableDeferred<Unit>()
        val prefs = MemoryPreferences()
        // The raw setting answers only when the test says so; the rollup setting answers at once.
        val gated = object : PreferenceStore {
            override fun <T> get(key: PrefKey<T>): Flow<T> =
                if (key.name == KeepHistoryPrefs.RAW_DAYS.name) {
                    flow {
                        rawReady.await()
                        prefs.get(key).collect { emit(it) }
                    }
                } else {
                    prefs.get(key)
                }

            override suspend fun <T> set(key: PrefKey<T>, value: T) = prefs.set(key, value)
        }
        val choice = KeepHistoryChoice()
        backgroundScope.launch { choice.follow(gated) }
        runCurrent()
        assertThat(choice.rules()).isEmpty()

        rawReady.complete(Unit)
        runCurrent()

        assertThat(choice.loaded).isTrue()
        assertThat(choice.rules()).isNotEmpty()
    }
}
