package dev.nightjar.mast.ui.settings.home

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Optional
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton

/** How often NightJar alerts. The order is the order of the segmented control. */
enum class AlertFrequencyChoice(val storedValue: String) {
    FEWER("fewer"),
    BALANCED("balanced"),
    MORE("more"),
    ;

    companion object {
        /** The choice of a stored value. A missing or unknown value gives [BALANCED], the default. */
        fun fromStored(value: String?): AlertFrequencyChoice = entries.firstOrNull { it.storedValue == value } ?: BALANCED
    }
}

/** The theme override. The order is the order of the segmented control. */
enum class ThemeChoice(val storedValue: String) {
    DARK("dark"),
    LIGHT("light"),
    SYSTEM("system"),
    ;

    companion object {
        /** The choice of a stored value. A missing or unknown value gives [SYSTEM], the default. */
        fun fromStored(value: String?): ThemeChoice = entries.firstOrNull { it.storedValue == value } ?: SYSTEM
    }
}

/**
 * The settings that the Settings screen stores itself.
 *
 * @property maskIdentifiers Mask identifiers in local logs. On by default.
 */
data class SettingsPrefs(
    val frequency: AlertFrequencyChoice = AlertFrequencyChoice.BALANCED,
    val maskIdentifiers: Boolean = true,
    val theme: ThemeChoice = ThemeChoice.SYSTEM,
)

/** Reads and writes [SettingsPrefs]. */
interface SettingsPreferences {
    /** The stored settings, then every change. A read error gives the defaults. */
    val prefs: Flow<SettingsPrefs>

    suspend fun setFrequency(choice: AlertFrequencyChoice)

    suspend fun setMaskIdentifiers(on: Boolean)

    suspend fun setTheme(choice: ThemeChoice)
}

/**
 * The alert frequency of the alert pipeline. The app binds it, and the Settings screen then reads
 * and writes the value that the pipeline uses. Without a binding, the screen keeps the value in
 * its own file and nothing else uses it.
 */
interface AlertFrequencyStore {
    /** The stored frequency, then every change. */
    val frequency: Flow<AlertFrequencyChoice>

    suspend fun setFrequency(choice: AlertFrequencyChoice)
}

/**
 * The monitoring setting: on, NightJar keeps watching the mobile network while it is closed (the
 * monitoring service and the recorder run); off, both stop. The app binds it. Without a binding
 * the Settings screen shows no monitoring switch.
 */
interface MonitoringSwitch {
    /** The stored setting, then every change. */
    val on: Flow<Boolean>

    /** Stores [on]. The monitoring service and the recorder follow at once. */
    suspend fun set(on: Boolean)
}

/** Marks the dispatcher for file work of the Settings screens. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class SettingsIo

/**
 * [SettingsPreferences] in the app's private shared preferences file [FILE].
 *
 * The app reads [prefs] for the log masking and the theme. With an [AlertFrequencyStore] bound,
 * the alert frequency is the value of the alert pipeline, and [KEY_ALERT_FREQUENCY] is not used.
 * A write error keeps the new value for this process only.
 */
@Singleton
class SharedSettingsPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
    @SettingsIo private val io: CoroutineDispatcher,
    pipelineFrequency: Optional<AlertFrequencyStore> = Optional.empty(),
) : SettingsPreferences {
    private val frequencyTarget: AlertFrequencyStore? = pipelineFrequency.orElse(null)
    private val state = MutableStateFlow<SettingsPrefs?>(null)
    private val lock = Mutex()
    private val file: SharedPreferences? by lazy {
        runCatching { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }.getOrNull()
    }

    private val local: Flow<SettingsPrefs> = flow {
        load()
        emitAll(state.filterNotNull())
    }

    override val prefs: Flow<SettingsPrefs> = frequencyTarget?.let { target ->
        combine(
            local,
            target.frequency.catch { e ->
                if (e is CancellationException) throw e
                emit(AlertFrequencyChoice.BALANCED)
            },
        ) { p, frequency -> p.copy(frequency = frequency) }.distinctUntilChanged()
    } ?: local

    override suspend fun setFrequency(choice: AlertFrequencyChoice) {
        val target = frequencyTarget
        if (target == null) {
            update({ it.copy(frequency = choice) }) { putString(KEY_ALERT_FREQUENCY, choice.storedValue) }
            return
        }
        try {
            target.setFrequency(choice)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The pipeline keeps its old value, and its flow still shows that value.
        }
    }

    override suspend fun setMaskIdentifiers(on: Boolean) {
        update({ it.copy(maskIdentifiers = on) }) { putBoolean(KEY_MASK_IDENTIFIERS, on) }
    }

    override suspend fun setTheme(choice: ThemeChoice) {
        update({ it.copy(theme = choice) }) { putString(KEY_THEME, choice.storedValue) }
    }

    private suspend fun load() {
        if (state.value != null) return
        lock.withLock {
            if (state.value != null) return
            state.value = withContext(io) {
                val stored = file
                runCatching {
                    SettingsPrefs(
                        frequency = AlertFrequencyChoice.fromStored(stored?.getString(KEY_ALERT_FREQUENCY, null)),
                        maskIdentifiers = stored?.getBoolean(KEY_MASK_IDENTIFIERS, true) ?: true,
                        theme = ThemeChoice.fromStored(stored?.getString(KEY_THEME, null)),
                    )
                }.getOrDefault(SettingsPrefs())
            }
        }
    }

    private suspend fun update(change: (SettingsPrefs) -> SettingsPrefs, write: SharedPreferences.Editor.() -> Unit) {
        load()
        lock.withLock {
            state.value = change(state.value ?: SettingsPrefs())
        }
        withContext(io) {
            runCatching { file?.edit()?.apply { write() }?.apply() }
        }
    }

    companion object {
        /** The shared preferences file name. */
        const val FILE: String = "nightjar_settings"

        /** `fewer`, `balanced` or `more`. Used only without an [AlertFrequencyStore]. */
        const val KEY_ALERT_FREQUENCY: String = "alert_frequency"

        /** True masks identifiers in local logs. Missing means true. */
        const val KEY_MASK_IDENTIFIERS: String = "mask_identifiers_in_logs"

        /** `dark`, `light` or `system`. */
        const val KEY_THEME: String = "theme"
    }
}
