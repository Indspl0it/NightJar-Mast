package dev.nightjar.mast.backend.mediatek.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.backend.mediatek.MediatekStubProvider
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import javax.inject.Singleton

/** Contributes the MediaTek backend stub to the set of observation providers. */
@Module
@InstallIn(SingletonComponent::class)
public object MediatekBackendModule {

    @Provides
    @Singleton
    public fun provideMediatekStubProvider(): MediatekStubProvider = MediatekStubProvider()

    @Provides
    @IntoSet
    public fun bindObservationProvider(provider: MediatekStubProvider): ObservationProvider = provider
}
