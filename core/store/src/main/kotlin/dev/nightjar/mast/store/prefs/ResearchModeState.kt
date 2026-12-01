package dev.nightjar.mast.store.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

/**
 * The research mode choice. [sinceMs] is the wall-clock time (epoch milliseconds) at which the
 * user turned the mode on. It is null when the mode is off. The wall clock can move back, so a
 * consumer that computes an age clamps `now - sinceMs` to zero or more.
 */
data class ResearchMode(val on: Boolean, val sinceMs: Long?) {
    companion object {
        val OFF = ResearchMode(on = false, sinceMs = null)
    }
}

/**
 * Research mode flag and its enable time, kept in a preferences DataStore. They survive a restart.
 *
 * Fail closed: a missing, unreadable or corrupt value means research mode is off. A stored "on"
 * without a valid enable time also means off. Until the stored value loads, [state] is off.
 * Turning the mode on or off needs no other step.
 *
 * Research mode lasts for one run of the app, like the setting that the bridge keeps in memory.
 * When [state] starts to collect, it first writes off, so a value that an earlier run or an
 * earlier install left in the file never turns the mode on. A new install and each cold start
 * begin with research mode off.
 *
 * The app shell holds a single instance, because only one DataStore may use a file at a time.
 */
class ResearchModeState(
    private val dataStore: DataStore<Preferences>,
    private val wallClockMillis: () -> Long,
    scope: CoroutineScope,
) {
    private val writeMutex = Mutex()

    // Done when the stored choice was set to off at the start. An enable waits for it.
    private val started = CompletableDeferred<Unit>()

    /** Counts the calls of [retry]. A failed read waits until the count differs from its start. */
    private val retries = MutableStateFlow(0L)

    /** Reads the choice again after a failed read. It does nothing while the reads work. */
    fun retry() {
        retries.update { it + 1L }
    }

    /**
     * The current choice. Other modules read this. A read error gives off, then the read waits,
     * with no timer, for a call of [retry]. Other errors are not caught. Before the first read,
     * the stored choice is set to off (see the class text).
     */
    val state: StateFlow<ResearchMode> = dataStore.data
        .map(::parse)
        .retryWhen { cause, _ ->
            if (cause !is IOException) {
                false
            } else {
                val seen = retries.value
                emit(ResearchMode.OFF)
                retries.first { it != seen }
                true
            }
        }
        .onStart {
            disable()
            started.complete(Unit)
        }
        .stateIn(scope, SharingStarted.Eagerly, ResearchMode.OFF)

    /**
     * Turns research mode on. Returns true when the mode is on afterwards. Returns false when the
     * value could not be saved. If the mode is already on, the enable time stays the same.
     */
    suspend fun enable(): Boolean {
        started.await()
        if (readStored().on) return true
        return writeMutex.withLock {
            if (readStored().on) return@withLock true
            val now = wallClockMillis()
            // A clock before 1970 cannot give a valid enable time, so the mode stays off.
            if (now < 0L) return@withLock false
            try {
                dataStore.edit {
                    it[ON_KEY] = true
                    it[SINCE_KEY] = now
                }
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    /**
     * Turns research mode off. Returns true when the mode is off afterwards. Returns false when
     * the value could not be saved.
     */
    suspend fun disable(): Boolean {
        return writeMutex.withLock {
            try {
                dataStore.edit {
                    it[ON_KEY] = false
                    it.remove(SINCE_KEY)
                }
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    private suspend fun readStored(): ResearchMode =
        try {
            parse(dataStore.data.first())
        } catch (_: IOException) {
            ResearchMode.OFF
        }

    companion object {
        /** The DataStore file name inside the app files folder. */
        const val FILE_NAME = "research_mode.preferences_pb"

        internal val ON_KEY = booleanPreferencesKey("research_mode_on")
        internal val SINCE_KEY = longPreferencesKey("research_mode_since_ms")

        internal fun parse(prefs: Preferences): ResearchMode {
            if (prefs[ON_KEY] != true) return ResearchMode.OFF
            val since = prefs[SINCE_KEY]
            if (since == null || since < 0L) return ResearchMode.OFF
            return ResearchMode(on = true, sinceMs = since)
        }

        /** Opens the DataStore in [FILE_NAME] inside [filesDir]. Create one instance only. */
        fun create(
            scope: CoroutineScope,
            wallClockMillis: () -> Long,
            filesDir: File,
        ): ResearchModeState {
            val store = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { File(filesDir, FILE_NAME) },
            )
            return ResearchModeState(store, wallClockMillis, scope)
        }
    }
}
