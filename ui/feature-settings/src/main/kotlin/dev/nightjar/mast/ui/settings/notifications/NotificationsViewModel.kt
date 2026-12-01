package dev.nightjar.mast.ui.settings.notifications

import androidx.lifecycle.ViewModel
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.settings.home.AlertFrequencyChoice
import dev.nightjar.mast.ui.settings.home.MorningSummaryStore
import dev.nightjar.mast.ui.settings.home.MorningSummaryTime
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.stateIn
import java.util.Optional
import javax.inject.Inject

/** What the muted-analyzer list knows. */
sealed interface MutedList {
    /** No mute source is in this build yet. */
    data object NotAvailable : MutedList

    /** The source has not answered yet, or it failed. */
    data object Unknown : MutedList

    /** The muted analyzers, sorted by name. Empty when nothing is muted. */
    data class Known(val analyzers: List<MutedAnalyzer>) : MutedList
}

/** The state of the Notifications screen. */
data class NotificationsUiState(
    val loading: Boolean = true,
    val prefs: NotificationPrefs = NotificationPrefs(),
    val muted: MutedList = MutedList.Unknown,
    val frequency: AlertFrequencyChoice = AlertFrequencyChoice.BALANCED,
    /** The morning summary time in minutes after midnight, or null when the build has no alarm store. */
    val morningMinute: Int? = null,
    /** The switches of the alerts about NightJar itself, or null when the build has no store for them. */
    val selfAlerts: SelfAlertPrefs? = SelfAlertPrefs(),
    val timeSheetOpen: Boolean = false,
)

/** The Notifications screen. Every change goes to the stores at once. */
@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val preferences: NotificationPreferences,
    private val mutes: Optional<MutedAnalyzerSource>,
    private val settings: SettingsPreferences,
    morningSummary: Optional<MorningSummaryStore> = Optional.empty(),
    selfAlertSwitches: Optional<SelfAlertSwitches> = Optional.empty(),
) : ViewModel() {
    private val morningTarget: MorningSummaryStore? = morningSummary.orElse(null)
    private val selfTarget: SelfAlertSwitches? = selfAlertSwitches.orElse(null)
    private val timeSheet = MutableStateFlow(false)

    private val morning: Flow<Int?> = morningTarget?.minuteOfDay
        ?.map<Int, Int?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(MorningSummaryTime.DEFAULT_MINUTE)
        }
        ?: flowOf(null)

    private val selfAlerts: Flow<SelfAlertPrefs?> = selfTarget?.prefs
        ?.map<SelfAlertPrefs, SelfAlertPrefs?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(SelfAlertPrefs())
        }
        ?: flowOf(SelfAlertPrefs())

    private val frequency: Flow<AlertFrequencyChoice> = settings.prefs
        .map { it.frequency }
        .catch { error ->
            if (error is CancellationException) throw error
            emit(AlertFrequencyChoice.BALANCED)
        }

    private val muted: Flow<MutedList> = if (mutes.isPresent) {
        mutes.get().muted
            .map<List<MutedAnalyzer>, MutedList> { list -> MutedList.Known(list.sortedBy { it.title.lowercase() }) }
            .onStart { emit(MutedList.Unknown) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(MutedList.Unknown)
            }
    } else {
        flowOf(MutedList.NotAvailable)
    }

    private val base: Flow<NotificationsUiState> = combine(
        preferences.prefs.catch { error ->
            if (error is CancellationException) throw error
            emit(NotificationPrefs())
        },
        muted,
        frequency,
    ) { prefs, list, level -> NotificationsUiState(loading = false, prefs = prefs, muted = list, frequency = level) }

    private val extras: Flow<Triple<Int?, SelfAlertPrefs?, Boolean>> =
        combine(morning, selfAlerts, timeSheet) { minute, self, open -> Triple(minute, self, open) }

    val uiState: StateFlow<NotificationsUiState> = combine(base, extras) { state, (minute, self, open) ->
        state.copy(morningMinute = minute, selfAlerts = self, timeSheetOpen = open && minute != null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), NotificationsUiState())

    fun setFrequency(choice: AlertFrequencyChoice) {
        viewModelScope.launch { settings.setFrequency(choice) }
    }

    fun setProtectionChanges(on: Boolean) {
        val target = selfTarget ?: return
        viewModelScope.launch { target.setProtectionChanges(on) }
    }

    fun setMonitoringProblems(on: Boolean) {
        val target = selfTarget ?: return
        viewModelScope.launch { target.setMonitoringProblems(on) }
    }

    fun openTimeSheet() {
        if (morningTarget != null) timeSheet.value = true
    }

    fun closeTimeSheet() {
        timeSheet.value = false
    }

    /** Stores the morning summary time. A time outside one day or a write error changes nothing. */
    fun setMorningSummary(minuteOfDay: Int) {
        val target = morningTarget ?: return
        if (minuteOfDay !in 0 until MorningSummaryTime.MINUTES_PER_DAY) return
        viewModelScope.launch {
            try {
                target.set(minuteOfDay)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w("NjNotifications", "The morning summary time was not saved.", e)
            }
        }
    }

    fun setLikelyAttack(on: Boolean) {
        viewModelScope.launch { preferences.setLikelyAttack(on) }
    }

    fun setWorthALook(mode: WorthALookMode) {
        viewModelScope.launch { preferences.setWorthALook(mode) }
    }

    fun setBackToNormal(on: Boolean) {
        viewModelScope.launch { preferences.setBackToNormal(on) }
    }

    /** Removes the mute of [analyzerId]. A failure leaves the list as it is. */
    fun unmute(analyzerId: String) {
        if (!mutes.isPresent || analyzerId.isBlank()) return
        viewModelScope.launch {
            try {
                mutes.get().unmute(analyzerId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The source still lists the analyzer, so the row stays and the user can try again.
            }
        }
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
    }
}
