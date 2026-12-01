package dev.nightjar.mast.app.wiring.settingsstores

import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettingsStore
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.settings.home.AlertFrequencyChoice
import dev.nightjar.mast.ui.settings.home.AlertFrequencyStore
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import dev.nightjar.mast.ui.settings.home.ThemeChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import javax.inject.Provider

/**
 * The "Alert frequency" choice of the Settings screen over the frequency that the alert pipeline
 * reads ([AlertSettingsStore]), so the choice changes how often NightJar alerts.
 */
class PipelineAlertFrequencyStore(private val store: AlertSettingsStore) : AlertFrequencyStore {
    override val frequency: Flow<AlertFrequencyChoice> =
        store.settings.map { choiceOf(it.frequency) }.distinctUntilChanged()

    override suspend fun setFrequency(choice: AlertFrequencyChoice) {
        store.setFrequency(frequencyOf(choice))
    }

    companion object {
        fun choiceOf(frequency: AlertFrequency): AlertFrequencyChoice = when (frequency) {
            AlertFrequency.FEWER -> AlertFrequencyChoice.FEWER
            AlertFrequency.BALANCED -> AlertFrequencyChoice.BALANCED
            AlertFrequency.MORE -> AlertFrequencyChoice.MORE
        }

        fun frequencyOf(choice: AlertFrequencyChoice): AlertFrequency = when (choice) {
            AlertFrequencyChoice.FEWER -> AlertFrequency.FEWER
            AlertFrequencyChoice.BALANCED -> AlertFrequency.BALANCED
            AlertFrequencyChoice.MORE -> AlertFrequency.MORE
        }
    }
}

/**
 * Applies the "Mask identifiers in logs" switch to the app logger ([NjLog.maskIdentifiers]) at
 * start and on every change. A read error keeps masking on, the safe default.
 */
class LogMaskingTask(
    private val preferences: Provider<SettingsPreferences>,
    private val scope: CoroutineScope,
    private val apply: (Boolean) -> Unit = { NjLog.maskIdentifiers = it },
) : AppStartTask {
    override val name: String = NAME
    override val order: Int = AppStartOrder.DEFAULT

    override fun start() {
        preferences.get().prefs
            .map { it.maskIdentifiers }
            .catch { e ->
                if (e is CancellationException) throw e
                emit(true)
            }
            .distinctUntilChanged()
            .onEach(apply)
            .launchIn(scope)
    }

    companion object {
        const val NAME: String = "log_masking"
    }
}

/**
 * Whether the app draws in dark colours for the "Theme" choice. A null choice (not read yet)
 * follows the system, the same as [ThemeChoice.SYSTEM].
 */
fun themeIsDark(choice: ThemeChoice?, systemDark: Boolean): Boolean = when (choice) {
    ThemeChoice.DARK -> true
    ThemeChoice.LIGHT -> false
    ThemeChoice.SYSTEM, null -> systemDark
}
