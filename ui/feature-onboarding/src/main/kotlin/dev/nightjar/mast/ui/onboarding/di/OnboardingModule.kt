package dev.nightjar.mast.ui.onboarding.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckSource
import dev.nightjar.mast.ui.onboarding.nav.OnboardingGateSlot
import dev.nightjar.mast.ui.onboarding.nav.OnboardingGraph
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/** The onboarding DataStore. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class OnboardingPrefs

/** The long-lived scope for onboarding writes. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class OnboardingScope

/**
 * Wires onboarding into the shell: the replay graph, the first-run gate on the Status content
 * slot, and the first-run store.
 */
@Module
@InstallIn(SingletonComponent::class)
object OnboardingModule {

    @Provides
    @Singleton
    @OnboardingPrefs
    fun dataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        PreferenceDataStoreFactory.create { context.preferencesDataStoreFile(DataStoreFirstRunStore.FILE_NAME) }

    @Provides
    @Singleton
    fun firstRunStore(@OnboardingPrefs dataStore: DataStore<Preferences>): FirstRunStore =
        DataStoreFirstRunStore(dataStore)

    @Provides
    @Singleton
    @OnboardingScope
    fun scope(@IoDispatcher ioDispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + ioDispatcher)

    @Provides
    @IntoSet
    fun graph(): FeatureGraph = OnboardingGraph()

    @Provides
    @IntoSet
    fun gate(store: FirstRunStore, @OnboardingScope scope: CoroutineScope): StateSlotProvider =
        OnboardingGateSlot(store, scope)
}

/**
 * The inputs that may not exist in this build yet. Each one is optional: a later task binds the
 * real source, and until then the screens show that the input is not available.
 */
@Module
@InstallIn(SingletonComponent::class)
interface OnboardingOptionalInputs {
    @BindsOptionalOf
    fun deviceCheckSource(): DeviceCheckSource

    @BindsOptionalOf
    fun policyEngine(): PolicyEngineApi
}
