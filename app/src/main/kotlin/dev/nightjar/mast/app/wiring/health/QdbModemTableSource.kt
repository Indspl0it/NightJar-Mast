package dev.nightjar.mast.app.wiring.health

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.api.provider.ModemInfoProvider
import dev.nightjar.mast.ui.health.state.modemdown.ModemTableSource
import dev.nightjar.mast.ui.health.state.modemdown.ModemTableState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Singleton

/**
 * The modem message table state of the Health banner, from the modem info of the bridge.
 *
 * It checks once for each new bridge session: a modem update needs a reboot, which starts a new
 * session. While the bridge is not up, the state is not known.
 *
 * - A bundled map matches the modem build: matched.
 * - Maps exist for this phone, but none matches the build: mismatched (the modem was updated).
 * - No map at all, or the build cannot be read: not known. A phone that never had a table gets no
 *   "modem updated" banner.
 *
 * NightJar has no table extraction from the modem firmware yet, so the state is never
 * [ModemTableState.EXTRACTABLE] and the banner never offers it. [extractFromModem] fails for that
 * reason, and the banner keeps its state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QdbModemTableSource(
    private val modemInfo: ModemInfoProvider,
    health: Flow<BridgeHealth>,
) : ModemTableSource {

    override val table: Flow<ModemTableState> = health
        .map { if (it.state == BridgeState.UP) Session(it.sessionId) else null }
        .distinctUntilChanged()
        .flatMapLatest { session -> if (session == null) flowOf(ModemTableState.UNKNOWN) else flow { emit(check()) } }
        .distinctUntilChanged()

    override suspend fun extractFromModem() {
        throw UnsupportedOperationException("This build cannot extract the modem table.")
    }

    private suspend fun check(): ModemTableState = try {
        stateOf(modemInfo.qdbStatus())
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        ModemTableState.UNKNOWN
    }

    private data class Session(val id: Long?)

    companion object {
        /** The banner state of [status]. */
        fun stateOf(status: QdbStatus): ModemTableState = when (status) {
            QdbStatus.MATCHED -> ModemTableState.MATCHED
            QdbStatus.MISMATCHED, QdbStatus.EXTRACTABLE -> ModemTableState.MISMATCHED
            QdbStatus.MISSING -> ModemTableState.UNKNOWN
        }
    }
}

/** Binds the Health modem table state to the bridge modem info. */
@Module
@InstallIn(SingletonComponent::class)
object ModemTableWiringModule {
    @Provides
    @Singleton
    fun modemTableSource(modemInfo: ModemInfoProvider, client: BridgeClient): ModemTableSource =
        QdbModemTableSource(modemInfo, client.health)
}
