package dev.nightjar.mast.app.wiring.settingsstores

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.ui.settings.data.HistoryRetentionStore
import javax.inject.Singleton

/**
 * Binds the Settings data choice to the store that its consumer reads: "Keep history" to the
 * recorder retention keys of the app settings store.
 */
@Module
@InstallIn(SingletonComponent::class)
object SettingsStoresModule {

    @Provides
    @Singleton
    fun historyRetentionStore(preferences: PreferenceStore): HistoryRetentionStore =
        KeepHistoryRetentionStore(preferences)
}
