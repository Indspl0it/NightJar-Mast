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
import dev.nightjar.mast.dal.registry.profile.OtaRat
import dev.nightjar.mast.ui.health.vm.ModemLogLimitSource
import dev.nightjar.mast.ui.health.vm.ModemRefusalSource
import dev.nightjar.mast.ui.map.tower.CellModemLogsSource
import dev.nightjar.mast.ui.protect.home.vm.ProtectModemLogsSource
import dev.nightjar.mast.ui.status.vm.StatusModemLogsSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Gives the Health screen the requests that the modem refuses on this phone, from the bridge health
 * (`Health.unsupported_requests`). The bridge client is read when the screen first collects. Also
 * gives the Health, cell, Status, SIM and Protect screens whether the modem logs of this phone are encrypted.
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
    ): ModemLogLimitSource = ModemLogLimitSource { modemLogsEncrypted(matched, io) }

    /** The same modem log state for the encryption row of the cell screen. */
    @Provides
    @Singleton
    fun cellModemLogsSource(
        matched: MatchedDeviceProfile,
        @IoDispatcher io: CoroutineDispatcher,
    ): CellModemLogsSource = CellModemLogsSource { modemLogsEncrypted(matched, io) }

    /** The same modem log state for the encryption line of each SIM on the Status and SIM screens. */
    @Provides
    @Singleton
    fun statusModemLogsSource(
        matched: MatchedDeviceProfile,
        @IoDispatcher io: CoroutineDispatcher,
    ): StatusModemLogsSource = StatusModemLogsSource { modemLogsEncrypted(matched, io) }

    /** The same modem log state for the Encryption column of the Protect allowed grid. */
    @Provides
    @Singleton
    fun protectModemLogsSource(
        matched: MatchedDeviceProfile,
        @IoDispatcher io: CoroutineDispatcher,
    ): ProtectModemLogsSource = ProtectModemLogsSource { modemLogsEncrypted(matched, io) }

    /**
     * True when the matched device profile says the modem logs are encrypted, for the whole phone or
     * for one network type. No match, or a profile that does not say so, gives false. The profile loads from the signed assets at the first use,
     * so it reads off the main thread.
     */
    internal fun modemLogsEncrypted(matched: MatchedDeviceProfile, io: CoroutineDispatcher): Flow<Boolean> = flow {
        val profile = matched.profile
        val encrypted = profile != null &&
            (profile.otaLogs == OtaLogs.ENCRYPTED || OtaRat.entries.any { profile.otaLogsOf(it) == OtaLogs.ENCRYPTED })
        NjLog.i(TAG, "The device profile says modem logs are encrypted: $encrypted.")
        emit(encrypted)
    }.flowOn(io)

    private const val TAG = "NightJarHealth"
}
