package dev.nightjar.mast.app.wiring.health

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.dal.registry.profile.OtaLogs
import dev.nightjar.mast.ui.health.vm.ModemLogLimitSource
import dev.nightjar.mast.ui.health.vm.ModemRefusalSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Gives the Health screen the requests that the modem refuses on this phone, from the bridge health
 * (`Health.unsupported_requests`). The bridge client is read when the screen first collects.
 */
@Module
@InstallIn(SingletonComponent::class)
object ModemRefusalWiringModule {
    @Provides
    @Singleton
    fun modemRefusalSource(client: Provider<BridgeClient>): ModemRefusalSource = ModemRefusalSource {
        client.get().health.map { it.unsupportedRequests }.distinctUntilChanged()
    }

    /**
     * Tells the Health screen whether the modem logs of this phone are encrypted, from the matched
     * device profile. No match, or a profile that does not say so, gives false: no limit line.
     */
    @Provides
    @Singleton
    fun modemLogLimitSource(
        matched: MatchedDeviceProfile,
        @IoDispatcher io: CoroutineDispatcher,
    ): ModemLogLimitSource = ModemLogLimitSource {
        // The profile loads from the signed assets at the first use, so it reads off the main thread.
        flow {
            val encrypted = matched.profile?.otaLogs == OtaLogs.ENCRYPTED
            NjLog.i(TAG, "The device profile says modem logs are encrypted: $encrypted.")
            emit(encrypted)
        }.flowOn(io)
    }

    private const val TAG = "NightJarHealth"
}
