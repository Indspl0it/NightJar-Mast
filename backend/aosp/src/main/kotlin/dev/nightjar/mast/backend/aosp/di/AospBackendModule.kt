package dev.nightjar.mast.backend.aosp.di

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.backend.aosp.carrier.CarrierConfigBaselineStore
import dev.nightjar.mast.backend.aosp.nfw.RequestorHasher
import dev.nightjar.mast.backend.aosp.observe.AospObservationProvider
import dev.nightjar.mast.backend.aosp.sim.IccidHasher
import dev.nightjar.mast.backend.aosp.sim.SimIdentityStore
import dev.nightjar.mast.backend.aosp.sim.SimInfoRootReader
import dev.nightjar.mast.backend.aosp.telephony.SelfInducedNetTypeWindow
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.CoroutineDispatcher
import java.util.Optional
import javax.inject.Singleton

/**
 * Contributes the AOSP observation provider to the set of observation providers.
 *
 * The app binds [IccidHasher], [RequestorHasher] (both to the keyed identifier hash of the store),
 * [SimIdentityStore] and [CarrierConfigBaselineStore] (both to its private storage). The allowed
 * network types action injects the [SelfInducedNetTypeWindow] singleton and records each change it
 * makes, so the network type collector can mark the change that follows as caused by NightJar.
 */
@Module
@InstallIn(SingletonComponent::class)
public object AospBackendModule {

    @Provides
    @Singleton
    public fun provideSelfInducedNetTypeWindow(): SelfInducedNetTypeWindow = SelfInducedNetTypeWindow()

    @Provides
    @Singleton
    public fun provideAospObservationProvider(
        @ApplicationContext context: Context,
        iccidHasher: IccidHasher,
        identityStore: SimIdentityStore,
        requestorHasher: RequestorHasher,
        selfInduced: SelfInducedNetTypeWindow,
        carrierBaselines: CarrierConfigBaselineStore,
        simInfoReader: Optional<SimInfoRootReader>,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): AospObservationProvider = AospObservationProvider.create(
        context = context,
        iccidHasher = iccidHasher,
        identityStore = identityStore,
        requestorHasher = requestorHasher,
        selfInduced = selfInduced,
        ioDispatcher = ioDispatcher,
        carrierBaselines = carrierBaselines,
        simInfoReader = simInfoReader.orElse(null),
    )

    @Provides
    @IntoSet
    public fun bindObservationProvider(provider: AospObservationProvider): ObservationProvider = provider
}

/**
 * The optional root read of the subscription table ([SimInfoRootReader]). The app binds it to its
 * root shell; without a binding the eSIM profile collector publishes nothing.
 */
@Module
@InstallIn(SingletonComponent::class)
public abstract class AospOptionalBindings {
    @BindsOptionalOf
    public abstract fun simInfoReader(): SimInfoRootReader
}
