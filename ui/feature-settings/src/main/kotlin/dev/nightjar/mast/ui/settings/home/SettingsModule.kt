package dev.nightjar.mast.ui.settings.home

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher

/**
 * The data sources of the Settings screen.
 *
 * The health feed comes from another module. Until a module binds it, the optional binding is
 * empty and the "Monitoring health" row says that the source is not available yet. Without restart
 * actions the restart rows are hidden. The sheet set is empty until the sheet modules contribute
 * to it.
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class SettingsModule {
    @BindsOptionalOf
    abstract fun healthFeed(): HealthFeed

    @BindsOptionalOf
    abstract fun restartActions(): RestartActions

    /** The alert frequency of the alert pipeline. The app binds it. */
    @BindsOptionalOf
    abstract fun alertFrequencyStore(): AlertFrequencyStore

    /** The monitoring setting. The app binds it; without it the switch is hidden. */
    @BindsOptionalOf
    abstract fun monitoringSwitch(): MonitoringSwitch

    /** The time of the morning summary. The app binds it to the digest alarm; without it the rows are hidden. */
    @BindsOptionalOf
    abstract fun morningSummaryStore(): MorningSummaryStore

    /** Whether research mode is on. The app binds it; without it the Research row shows no state word. */
    @BindsOptionalOf
    abstract fun researchModeReader(): ResearchModeReader

    @Multibinds
    abstract fun sheetContributions(): Set<SettingsSheetContribution>

    @Binds
    abstract fun preferences(store: SharedSettingsPreferences): SettingsPreferences

    @Binds
    abstract fun deviceInfo(info: AndroidSettingsDeviceInfo): SettingsDeviceInfo

    companion object {
        @Provides
        @SettingsIo
        fun io(@IoDispatcher ioDispatcher: CoroutineDispatcher): CoroutineDispatcher = ioDispatcher
    }
}
