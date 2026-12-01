package dev.nightjar.mast.ui.onboarding.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Whether the user finished onboarding once. */
interface FirstRunStore {
    /** True after the first run finished. A read error gives false, so onboarding shows again. */
    val complete: Flow<Boolean>

    /** Stores that the first run finished. */
    suspend fun markComplete()
}

/** [FirstRunStore] in a preferences DataStore, under the key `firstRunComplete`. */
class DataStoreFirstRunStore(private val dataStore: DataStore<Preferences>) : FirstRunStore {

    override val complete: Flow<Boolean> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { it[KEY] == true }
        .distinctUntilChanged()

    override suspend fun markComplete() {
        dataStore.edit { it[KEY] = true }
    }

    companion object {
        /** The preference key of the flag. */
        val KEY: Preferences.Key<Boolean> = booleanPreferencesKey("firstRunComplete")

        /** The DataStore file name. */
        const val FILE_NAME: String = "onboarding"
    }
}
