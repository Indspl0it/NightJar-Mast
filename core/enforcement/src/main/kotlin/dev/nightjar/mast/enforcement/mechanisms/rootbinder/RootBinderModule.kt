package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort

/**
 * The Hilt bindings of the root binder invoker. The invoker has an `@Inject` constructor. The app
 * binds [RootHelperLauncher] to the bridge launcher, the only class that may start a process.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RootBinderModule {
    /** The network-type controller reads and writes the mask through the invoker. */
    @Binds
    abstract fun allowedTypesPort(port: RootBinderAllowedTypesPort): AllowedNetworkTypesPort
}
