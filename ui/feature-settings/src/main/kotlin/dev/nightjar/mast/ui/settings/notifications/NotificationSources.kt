package dev.nightjar.mast.ui.settings.notifications

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.nightjar.mast.ui.settings.home.SettingsIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/** How a "Suspicious" alert reaches the user. The order is the order on the screen. */
enum class WorthALookMode(val storedValue: String) {
    /** A silent notification at once. */
    SILENT("silent"),

    /** Held to the morning digest. */
    DIGEST("digest"),
    ;

    companion object {
        val DEFAULT: WorthALookMode = SILENT

        /** The mode of a stored value. A missing or unknown value gives [DEFAULT]. */
        fun fromStored(value: String?): WorthALookMode = entries.firstOrNull { it.storedValue == value } ?: DEFAULT
    }
}

/** The notification settings. Threat and Back to normal are on by default. */
data class NotificationPrefs(
    val likelyAttack: Boolean = true,
    val worthALook: WorthALookMode = WorthALookMode.DEFAULT,
    val backToNormal: Boolean = true,
)

/** Reads and writes [NotificationPrefs]. */
interface NotificationPreferences {
    /** The stored settings, then every change. A read error gives the defaults. */
    val prefs: Flow<NotificationPrefs>

    suspend fun setLikelyAttack(on: Boolean)

    suspend fun setWorthALook(mode: WorthALookMode)

    suspend fun setBackToNormal(on: Boolean)
}

/**
 * The store of the switches that the alert pipeline reads. The app binds it, so the switches on
 * this screen and the alerts that the pipeline posts use one store.
 */
interface AlertNotificationStore : NotificationPreferences

/**
 * [NotificationPreferences] over the store that the alert pipeline reads.
 *
 * - With an [AlertNotificationStore] bound, every read and write goes to it. A read error gives
 *   the defaults, and a write error keeps the old value in that store.
 * - Without it, the values stay in the shared settings file [FILE] for this build. No alert
 *   pipeline reads that file.
 */
@Singleton
class SharedNotificationPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
    @SettingsIo private val io: CoroutineDispatcher,
    pipelineStore: Optional<AlertNotificationStore>,
) : NotificationPreferences {
    private val target: AlertNotificationStore? = pipelineStore.orElse(null)
    private val state = MutableStateFlow<NotificationPrefs?>(null)
    private val lock = Mutex()
    private val file: SharedPreferences? by lazy {
        runCatching { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }.getOrNull()
    }

    override val prefs: Flow<NotificationPrefs> = target?.prefs
        ?.catch { e ->
            if (e is CancellationException) throw e
            emit(NotificationPrefs())
        }
        ?: flow {
            load()
            emitAll(state.filterNotNull())
        }

    override suspend fun setLikelyAttack(on: Boolean) {
        val store = target ?: return update({ it.copy(likelyAttack = on) }) { putBoolean(KEY_LIKELY_ATTACK, on) }
        writeSafely { store.setLikelyAttack(on) }
    }

    override suspend fun setWorthALook(mode: WorthALookMode) {
        val store = target ?: return update({ it.copy(worthALook = mode) }) { putString(KEY_WORTH_A_LOOK, mode.storedValue) }
        writeSafely { store.setWorthALook(mode) }
    }

    override suspend fun setBackToNormal(on: Boolean) {
        val store = target ?: return update({ it.copy(backToNormal = on) }) { putBoolean(KEY_BACK_TO_NORMAL, on) }
        writeSafely { store.setBackToNormal(on) }
    }

    /** Runs [write]. A failed write keeps the old value: the store flow then shows it again. */
    private suspend fun writeSafely(write: suspend () -> Unit) {
        try {
            write()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The pipeline store keeps its old value, and its flow still shows that value.
        }
    }

    private suspend fun load() {
        if (state.value != null) return
        lock.withLock {
            if (state.value != null) return
            state.value = withContext(io) {
                val stored = file
                runCatching {
                    NotificationPrefs(
                        likelyAttack = stored?.getBoolean(KEY_LIKELY_ATTACK, true) ?: true,
                        worthALook = WorthALookMode.fromStored(stored?.getString(KEY_WORTH_A_LOOK, null)),
                        backToNormal = stored?.getBoolean(KEY_BACK_TO_NORMAL, true) ?: true,
                    )
                }.getOrDefault(NotificationPrefs())
            }
        }
    }

    private suspend fun update(
        change: (NotificationPrefs) -> NotificationPrefs,
        write: SharedPreferences.Editor.() -> Unit,
    ) {
        load()
        lock.withLock { state.value = change(state.value ?: NotificationPrefs()) }
        withContext(io) {
            runCatching { file?.edit()?.apply { write() }?.apply() }
        }
    }

    companion object {
        const val FILE: String = "nightjar_settings"
        const val KEY_LIKELY_ATTACK: String = "notify_likely_attack"
        const val KEY_WORTH_A_LOOK: String = "notify_worth_a_look"
        const val KEY_BACK_TO_NORMAL: String = "notify_back_to_normal"
    }
}

/**
 * One analyzer that the user muted.
 *
 * @property analyzerId The stable analyzer ID.
 * @property title The analyzer name in the user's language.
 * @property untilMs The end of the mute, or null for a mute until the user removes it.
 */
data class MutedAnalyzer(val analyzerId: String, val title: String, val untilMs: Long?)

/**
 * The muted analyzers. The alert module binds it; until then the screen says "Not available yet".
 */
interface MutedAnalyzerSource {
    /** The muted analyzers, then every change. */
    val muted: Flow<List<MutedAnalyzer>>

    /** Removes the mute of [analyzerId]. Does nothing when it is not muted. */
    suspend fun unmute(analyzerId: String)
}

/**
 * The notification channel IDs. They match the channels that the alert module creates; this
 * module cannot depend on it, so the IDs are repeated here.
 */
object AlertChannels {
    const val LIKELY: String = "nj_likely"
    const val WORTH: String = "nj_worth"
    const val DIGEST: String = "nj_digest"
    const val NORMAL: String = "nj_normal"
}

/** The switches of the two alerts about NightJar itself. Both are on by default. */
data class SelfAlertPrefs(
    val protectionChanges: Boolean = true,
    val monitoringProblems: Boolean = true,
)

/**
 * The switches of the alerts about NightJar itself: a protection change that was held or failed,
 * and a part of monitoring that should run and has stopped. The app binds it to the alert
 * pipeline. Without a binding both switches still show, on, and a change is not stored.
 */
interface SelfAlertSwitches {
    /** The stored switches, then every change. */
    val prefs: Flow<SelfAlertPrefs>

    suspend fun setProtectionChanges(on: Boolean)

    suspend fun setMonitoringProblems(on: Boolean)
}
