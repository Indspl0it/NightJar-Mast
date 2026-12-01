package dev.nightjar.mast.backend.iradio3.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.backend.iradio3.observe.Hal3ObservationProvider
import dev.nightjar.mast.backend.iradio3.observe.NoRouteHal3EventSource
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import javax.inject.Singleton

/**
 * Contributes the radio interface 3.0 observation provider to the set of observation providers.
 *
 * The app has no hook-free route for the transparency reports, so the provider uses
 * [NoRouteHal3EventSource]. Its probe still records each security API, so the capability report
 * says exactly why the reports are not available.
 *
 * The LSPosed hook already sends the same two reports as events through the hook observation
 * provider. A second source here would count each report twice, so this provider keeps the honest
 * "no route" source and never invents a report.
 */
@Module
@InstallIn(SingletonComponent::class)
public object IRadio3BackendModule {

    @Provides
    @Singleton
    public fun provideHal3ObservationProvider(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): Hal3ObservationProvider = Hal3ObservationProvider.create(context, NoRouteHal3EventSource(), ioDispatcher)

    @Provides
    @IntoSet
    public fun bindObservationProvider(provider: Hal3ObservationProvider): ObservationProvider = provider
}
