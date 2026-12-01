package dev.nightjar.mast.app.wiring.settingsstores

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.settings.AlertSettingsStore
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.ui.settings.home.AlertFrequencyStore
import dev.nightjar.mast.ui.settings.home.MorningSummaryStore
import dev.nightjar.mast.ui.settings.home.ResearchModeReader
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Connects the Settings choices to the parts that use them: the alert frequency to the alert
 * pipeline settings, and the log masking switch to the app logger. The theme is read by the
 * activities.
 */
@Module
@InstallIn(SingletonComponent::class)
object SettingsEffectsModule {

    @Provides
    @Singleton
    fun alertFrequencyStore(store: AlertSettingsStore): AlertFrequencyStore = PipelineAlertFrequencyStore(store)

    @Provides
    @Singleton
    fun morningSummaryStore(store: AlertSettingsStore): MorningSummaryStore = PipelineMorningSummaryStore(store)

    @Provides
    @Singleton
    fun researchModeReader(store: ResearchModeStore): ResearchModeReader = StoreResearchModeReader(store)

    @Provides
    @IntoSet
    fun logMaskingTask(
        preferences: Provider<SettingsPreferences>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = LogMaskingTask(preferences, scope)
}
