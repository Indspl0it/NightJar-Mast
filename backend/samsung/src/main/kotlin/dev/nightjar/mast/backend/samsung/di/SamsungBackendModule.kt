package dev.nightjar.mast.backend.samsung.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.backend.samsung.SamsungStubProvider
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import javax.inject.Singleton

/** Contributes the Samsung backend stub to the set of observation providers. */
@Module
@InstallIn(SingletonComponent::class)
public object SamsungBackendModule {

    @Provides
    @Singleton
    public fun provideSamsungStubProvider(): SamsungStubProvider = SamsungStubProvider()

    @Provides
    @IntoSet
    public fun bindObservationProvider(provider: SamsungStubProvider): ObservationProvider = provider
}
