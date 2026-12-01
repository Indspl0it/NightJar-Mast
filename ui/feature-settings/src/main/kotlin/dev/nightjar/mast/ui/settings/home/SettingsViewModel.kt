package dev.nightjar.mast.ui.settings.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.ui.settings.data.HistoryStorageSize
import dev.nightjar.mast.ui.settings.notifications.MutedAnalyzerSource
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
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** What the "Monitoring health" row knows. */
sealed interface HealthSummary {
    /** No health source is in this build yet. */
    data object NotAvailable : HealthSummary

    /** The source has not answered yet, or it failed. */
    data object Unknown : HealthSummary

    /** The last health report. [restartsThisWeek] counts modem restarts in the 7 days before it. */
    data class Known(val monitoring: MonitoringState, val restartsThisWeek: Int) : HealthSummary
}

/**
 * The state of the Settings screen.
 *
 * @property loading True until the stored settings are read.
 * @property alertsPerWeek The expected alerts per week of [frequency], or null with no estimate.
 * @property sheets The rows whose sheet is in this build, with their second line (null when not
 *   known yet).
 * @property openSheet The sheet that is open, or null.
 * @property restart The restart rows. Hidden when the build has no restart actions.
 * @property monitoring The monitoring setting, or null when the build has no monitoring switch
 *   (the row is then hidden).
 */
data class SettingsUiState(
    val loading: Boolean = true,
    val frequency: AlertFrequencyChoice = AlertFrequencyChoice.BALANCED,
    val alertsPerWeek: Double? = null,
    val maskIdentifiers: Boolean = true,
    val monitoring: Boolean? = null,
    val theme: ThemeChoice = ThemeChoice.SYSTEM,
    val health: HealthSummary = HealthSummary.Unknown,
    val sheets: Map<SettingsSheetKey, String?> = emptyMap(),
    val openSheet: SettingsSheetKey? = null,
    val deviceName: String? = null,
    val versionName: String? = null,
    val restart: RestartUiState = RestartUiState(),
    val morningMinute: Int? = null,
    val research: Boolean? = null,
    val storageBytes: Long? = null,
    val mutedCount: Int? = null,
)

/** The values that come from optional sources, joined once so the state needs one combine slot. */
private data class Extras(
    val morningMinute: Int?,
    val research: Boolean?,
    val storageBytes: Long?,
    val mutedCount: Int?,
)

/** The Settings screen. Every change goes to [SettingsPreferences] at once. */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferences: SettingsPreferences,
    healthFeed: Optional<HealthFeed>,
    contributions: Set<@JvmSuppressWildcards SettingsSheetContribution>,
    deviceInfo: SettingsDeviceInfo,
    restartActions: Optional<RestartActions> = Optional.empty(),
    monitoringSwitch: Optional<MonitoringSwitch> = Optional.empty(),
    morningSummary: Optional<MorningSummaryStore> = Optional.empty(),
    researchMode: Optional<ResearchModeReader> = Optional.empty(),
    storageSize: Optional<HistoryStorageSize> = Optional.empty(),
    mutes: Optional<MutedAnalyzerSource> = Optional.empty(),
) : ViewModel() {

    private val morningTarget: MorningSummaryStore? = morningSummary.orElse(null)
    private val storageSource: HistoryStorageSize? = storageSize.orElse(null)

    private val monitoringTarget: MonitoringSwitch? = monitoringSwitch.orElse(null)

    /**
     * The monitoring setting, or null without a switch. A read error shows "on", the default of
     * the setting, so the switch never reads off while monitoring runs.
     */
    private val monitoring: Flow<Boolean?> = monitoringTarget?.on
        ?.map<Boolean, Boolean?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(MONITORING_DEFAULT)
        }
        ?: flowOf(null)

    private val restarts = RestartRows(restartActions.orElse(null), viewModelScope)

    /** One sheet per key. With two contributions for a key, the one with the lowest class name wins. */
    val sheetContent: Map<SettingsSheetKey, SettingsSheetContribution> = contributions
        .groupBy { it.key }
        .mapValues { (_, list) -> list.minBy { it.javaClass.name } }

    private val openSheet = MutableStateFlow<SettingsSheetKey?>(null)

    private val health: Flow<HealthSummary> = if (healthFeed.isPresent) {
        healthFeed.get().health()
            .map<HealthStatus, HealthSummary> { summaryOf(it) }
            .onStart { emit(HealthSummary.Unknown) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(HealthSummary.Unknown)
            }
    } else {
        flowOf(HealthSummary.NotAvailable)
    }

    private val summaries: Flow<Map<SettingsSheetKey, String?>> = if (sheetContent.isEmpty()) {
        flowOf(emptyMap())
    } else {
        val keys = sheetContent.keys.sorted()
        combine(
            keys.map { key ->
                sheetContent.getValue(key).summary
                    .onStart { emit(null) }
                    .catch { error ->
                        if (error is CancellationException) throw error
                        emit(null)
                    }
            },
        ) { values -> keys.zip(values.toList()).toMap() }
    }

    private val prefs: Flow<SettingsPrefs> = preferences.prefs.catch { error ->
        if (error is CancellationException) throw error
        emit(SettingsPrefs())
    }

    /** The morning summary time, or null without a store. A read error shows the default time. */
    private val morning: Flow<Int?> = morningTarget?.minuteOfDay
        ?.map<Int, Int?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(MorningSummaryTime.DEFAULT_MINUTE)
        }
        ?: flowOf(null)

    /** Research mode on or off, or null when the build cannot tell. */
    private val research: Flow<Boolean?> = researchMode.orElse(null)?.enabled
        ?.map<Boolean, Boolean?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(null)
        }
        ?: flowOf(null)

    /** The disk size of the history. It reads again each time a sheet opens or closes, so a wipe shows. */
    private val storage: Flow<Long?> = openSheet.map {
        try {
            storageSource?.bytes()?.takeIf { it >= 0 }
        } catch (error: CancellationException) {
            throw error
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null
        }
    }

    /** The number of muted checks, or null when the count is not known. */
    private val mutedCount: Flow<Int?> = mutes.orElse(null)?.muted
        ?.map<List<*>, Int?> { it.size }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(null)
        }
        ?: flowOf(null)

    private val extras: Flow<Extras> = combine(morning, research, storage, mutedCount, ::Extras)

    private val prefsAndMonitoring: Flow<Pair<SettingsPrefs, Boolean?>> = combine(prefs, monitoring) { p, m -> p to m }

    private val device = deviceInfo.deviceName to deviceInfo.versionName

    val uiState: StateFlow<SettingsUiState> = combine(
        prefsAndMonitoring,
        health,
        summaries,
        openSheet,
        combine(restarts.state, extras) { r, x -> r to x },
    ) { (p, m), h, s, open, (r, x) ->
        SettingsUiState(
            loading = false,
            frequency = p.frequency,
            alertsPerWeek = alertsPerWeek(p.frequency),
            maskIdentifiers = p.maskIdentifiers,
            monitoring = m,
            theme = p.theme,
            health = h,
            sheets = s,
            openSheet = open?.takeIf { it in s },
            deviceName = device.first,
            versionName = device.second,
            restart = r,
            morningMinute = x.morningMinute,
            research = x.research,
            storageBytes = x.storageBytes,
            mutedCount = x.mutedCount,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = SettingsUiState(deviceName = device.first, versionName = device.second),
    )

    fun setFrequency(choice: AlertFrequencyChoice) {
        viewModelScope.launch { preferences.setFrequency(choice) }
    }

    fun setMaskIdentifiers(on: Boolean) {
        viewModelScope.launch { preferences.setMaskIdentifiers(on) }
    }

    fun setTheme(choice: ThemeChoice) {
        viewModelScope.launch { preferences.setTheme(choice) }
    }

    /**
     * Switches monitoring on or off at once. Without a switch it does nothing. A write error is
     * logged by the store; the switch then keeps showing the stored value.
     */
    fun setMonitoring(on: Boolean) {
        val target = monitoringTarget ?: return
        viewModelScope.launch {
            try {
                target.set(on)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The monitoring setting was not saved.", e)
            }
        }
    }

    /**
     * Stores the morning summary time. Without a store it does nothing. A write error is logged and
     * the row keeps showing the stored time.
     */
    fun setMorningSummary(minuteOfDay: Int) {
        val target = morningTarget ?: return
        if (minuteOfDay !in 0 until MorningSummaryTime.MINUTES_PER_DAY) return
        viewModelScope.launch {
            try {
                target.set(minuteOfDay)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The morning summary time was not saved.", e)
            }
        }
    }

    /** Opens the sheet of [key]. A key whose sheet is not in this build does nothing. */
    fun openSheet(key: SettingsSheetKey) {
        if (key in sheetContent) openSheet.value = key
    }

    fun closeSheet() {
        openSheet.value = null
    }

    /** Starts [action]. A tap while its row cannot be tapped (a call, another restart) does nothing. */
    fun restart(action: RestartAction) {
        restarts.restart(action)
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
        private const val TAG: String = "NjSettings"

        /** The default of the monitoring setting. */
        const val MONITORING_DEFAULT: Boolean = true
        private const val WEEK_MS: Long = 7L * 24 * 60 * 60 * 1000

        /**
         * The expected alerts per week. Only "Balanced" has an estimate today (about 1 a week);
         * the others have none until the alert history gives one.
         */
        fun alertsPerWeek(choice: AlertFrequencyChoice): Double? = when (choice) {
            AlertFrequencyChoice.BALANCED -> 1.0
            AlertFrequencyChoice.FEWER, AlertFrequencyChoice.MORE -> null
        }

        fun summaryOf(status: HealthStatus): HealthSummary {
            val since = status.updatedMs - WEEK_MS
            return HealthSummary.Known(
                monitoring = status.monitoring,
                restartsThisWeek = status.restarts.count { it.atMs >= since && it.atMs <= status.updatedMs },
            )
        }
    }
}
