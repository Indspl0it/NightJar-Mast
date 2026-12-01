package dev.nightjar.mast.enforcement.mechanisms.nettype

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * The Hilt bindings of the network-type controller. The controller has an `@Inject` constructor.
 * The [AllowedNetworkTypesPort] comes from the root binder invoker.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class NetworkTypeModule {
    /** The state file in the no-backup folder of the app. */
    @Binds
    @Singleton
    abstract fun store(store: FileNetworkTypeStore): NetworkTypeStore
}
