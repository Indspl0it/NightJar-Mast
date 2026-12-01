package dev.nightjar.mast.ui.settings.data

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.nightjar.mast.ui.settings.home.SettingsIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/** How long NightJar keeps its history. The order is the order on the sheet. */
enum class RetentionChoice(val days: Int) {
    WEEK(7),
    MONTH(30),
    QUARTER(90),
    YEAR(365),
    ;

    companion object {
        val DEFAULT: RetentionChoice = MONTH

        /** The choice of a stored day count. A missing or unknown value gives [DEFAULT]. */
        fun fromDays(days: Int?): RetentionChoice = entries.firstOrNull { it.days == days } ?: DEFAULT
    }
}

/** The data settings. */
data class DataPrefs(
    val retention: RetentionChoice = RetentionChoice.DEFAULT,
)

/** Reads and writes [DataPrefs]. */
interface DataPreferences {
    /** The stored settings, then every change. A read error gives the defaults. */
    val prefs: Flow<DataPrefs>

    suspend fun setRetention(choice: RetentionChoice)
}

/**
 * The store that the recorder retention job reads. The app binds it, so the "Keep history" choice
 * and the job that deletes old rows use one store.
 */
interface HistoryRetentionStore {
    /** The stored choice, then every change. */
    val retention: Flow<RetentionChoice>

    suspend fun setRetention(choice: RetentionChoice)
}

/**
 * [DataPreferences] over the stores that the consumers read.
 *
 * - With a [HistoryRetentionStore] bound, the retention choice is read from and written to that
 *   store.
 * - Without a bound store, the choice stays in the app's private shared preferences file [FILE]. No
 *   consumer reads that file, so it only keeps the choice of a build without the consumer.
 * - A read error gives the default. A write error keeps the old value in the consumer store.
 */
@Singleton
class SharedDataPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
    @SettingsIo private val io: CoroutineDispatcher,
    retentionStore: Optional<HistoryRetentionStore>,
) : DataPreferences {
    private val retentionTarget: HistoryRetentionStore? = retentionStore.orElse(null)
    private val state = MutableStateFlow<DataPrefs?>(null)
    private val lock = Mutex()
    private val file: SharedPreferences? by lazy {
        runCatching { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }.getOrNull()
    }

    private val local: Flow<DataPrefs> = flow {
        load()
        emitAll(state.filterNotNull())
    }

    private val retention: Flow<RetentionChoice> = retentionTarget?.retention
        ?.catch { e ->
            if (e is CancellationException) throw e
            emit(RetentionChoice.DEFAULT)
        }
        ?: local.map { it.retention }

    override val prefs: Flow<DataPrefs> = retention.map { DataPrefs(it) }
        .distinctUntilChanged()

    override suspend fun setRetention(choice: RetentionChoice) {
        val target = retentionTarget
        if (target != null) {
            writeSafely { target.setRetention(choice) }
            return
        }
        update({ it.copy(retention = choice) }) { putInt(KEY_RETENTION_DAYS, choice.days) }
    }

    /** Runs [write]. A failed write keeps the old value: the store flow then shows it again. */
    private suspend fun writeSafely(write: suspend () -> Unit) {
        try {
            write()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The consumer store keeps its old value, and its flow still shows that value.
        }
    }

    private suspend fun load() {
        if (state.value != null) return
        lock.withLock {
            if (state.value != null) return
            state.value = withContext(io) {
                val stored = file
                runCatching {
                    DataPrefs(
                        retention = RetentionChoice.fromDays(
                            stored?.takeIf { it.contains(KEY_RETENTION_DAYS) }?.getInt(KEY_RETENTION_DAYS, 0),
                        ),
                    )
                }.getOrDefault(DataPrefs())
            }
        }
    }

    private suspend fun update(change: (DataPrefs) -> DataPrefs, write: SharedPreferences.Editor.() -> Unit) {
        load()
        lock.withLock { state.value = change(state.value ?: DataPrefs()) }
        withContext(io) {
            runCatching { file?.edit()?.apply { write() }?.apply() }
        }
    }

    companion object {
        /** The shared preferences file name. The Settings screen uses the same file. */
        const val FILE: String = "nightjar_settings"

        /** The history retention in days: 7, 30, 90 or 365. Used only without a [HistoryRetentionStore]. */
        const val KEY_RETENTION_DAYS: String = "history_retention_days"
    }
}
