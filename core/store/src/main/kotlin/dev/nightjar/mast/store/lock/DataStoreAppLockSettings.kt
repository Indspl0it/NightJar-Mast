package dev.nightjar.mast.store.lock

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException

/**
 * App lock settings kept in a preferences DataStore. They survive a restart.
 *
 * Fail closed: a file that cannot be read counts as "lock on". A corrupt file is replaced
 * with "lock on" and the user chooses again. A missing value means the user has not chosen
 * yet, so the lock is off. Until the stored relock delay loads, the strictest delay applies.
 *
 * A read error (IOException) emits the fail-closed value and waits, with no timer, for a call of
 * [retry] (the app calls it when it comes to the front or the user unlocks the phone). Then it
 * reads again, so the real values return when the file recovers. Other errors are not retried.
 *
 * Only one instance may exist for a file. The app shell creates it once and holds it.
 */
class DataStoreAppLockSettings(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
) : AppLockSettings {

    /** Counts the calls of [retry]. A failed read waits until the count differs from its start. */
    private val retries = MutableStateFlow(0L)

    /** Reads the settings again after a failed read. It does nothing while the reads work. */
    fun retry() {
        retries.update { it + 1L }
    }

    override val enabled: Flow<Boolean> = dataStore.data
        .map { it[ENABLED_KEY] ?: false }
        .retryWhen { cause, _ ->
            if (cause !is IOException) {
                false
            } else {
                val seen = retries.value
                emit(true)
                retries.first { it != seen }
                true
            }
        }

    override val relockDelay: StateFlow<RelockDelay> = dataStore.data
        .map { prefs -> prefs[DELAY_KEY]?.let(::delayOrDefault) ?: RelockDelay.DEFAULT }
        .retryWhen { cause, _ ->
            if (cause !is IOException) {
                false
            } else {
                val seen = retries.value
                emit(RelockDelay.IMMEDIATELY)
                retries.first { it != seen }
                true
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, RelockDelay.IMMEDIATELY)

    override suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { it[ENABLED_KEY] = enabled }
    }

    override suspend fun setRelockDelay(delay: RelockDelay) {
        dataStore.edit { it[DELAY_KEY] = delay.name }
    }

    companion object {
        /** Fixed file name inside the app files directory. DataStore needs this suffix. */
        const val FILE_NAME = "app_lock.preferences_pb"

        internal val ENABLED_KEY = booleanPreferencesKey("app_lock_enabled")
        internal val DELAY_KEY = stringPreferencesKey("app_lock_relock_delay")

        private fun delayOrDefault(name: String): RelockDelay =
            RelockDelay.values().firstOrNull { it.name == name } ?: RelockDelay.DEFAULT

        /** Opens the DataStore in [filesDir]. The shell calls this once and holds the result. */
        fun create(scope: CoroutineScope, filesDir: File): DataStoreAppLockSettings =
            create(scope) { File(filesDir, FILE_NAME) }

        /** Opens the DataStore in [file]. Only one DataStore may use a file at a time. */
        fun create(scope: CoroutineScope, file: () -> File): DataStoreAppLockSettings {
            val store = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { preferencesOf(ENABLED_KEY to true) },
                scope = scope,
                produceFile = file,
            )
            return DataStoreAppLockSettings(store, scope)
        }
    }
}
