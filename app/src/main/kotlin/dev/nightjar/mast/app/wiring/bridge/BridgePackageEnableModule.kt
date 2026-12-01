package dev.nightjar.mast.app.wiring.bridge

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The one sender of package changes to the bridge. Both the log upload disable and the carrier app
 * disable use it.
 */
@Module
@InstallIn(SingletonComponent::class)
object BridgePackageEnableModule {
    @Provides
    @Singleton
    fun bridgePackageEnable(
        requests: Provider<BridgeRequests>,
    ): BridgePackageEnable = BridgePackageEnable(requests = { requests.get() })
}
