package dev.nightjar.mast.backend.bridgeclient.di

import android.content.Context
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeConnectTriggers
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeSessionConfigSource
import dev.nightjar.mast.backend.bridgeclient.ipc.FileCursorStore
import dev.nightjar.mast.backend.bridgeclient.ipc.FileModemRestartMarkStore
import dev.nightjar.mast.backend.bridgeclient.ipc.ModemRestartLedger
import dev.nightjar.mast.backend.bridgeclient.ipc.LocalSocketTransport
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import java.io.File
import javax.inject.Singleton

/**
 * Provides one bridge client for the app, on the abstract Unix socket of the bridge.
 *
 * The app binds [BridgeSessionConfigSource] (bundled profile, app UID, certificate pin, mask set
 * of the mode). The backend that forwards bridge events calls [BridgeClient.start].
 */
@Module
@InstallIn(SingletonComponent::class)
object BridgeClientModule {

    /**
     * Counts each modem restart once, also a restart that came while the app was not running. The
     * mark is in no-backup storage: it belongs to this device and this bridge record.
     */
    @Provides
    @Singleton
    fun provideModemRestartLedger(@ApplicationContext context: Context): ModemRestartLedger =
        ModemRestartLedger(FileModemRestartMarkStore(File(context.noBackupFilesDir, RESTART_MARK_FILE_NAME)))

    @Provides
    @Singleton
    fun provideBridgeClient(
        @ApplicationContext context: Context,
        configSource: BridgeSessionConfigSource,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        restartLedger: ModemRestartLedger,
    ): BridgeClient = BridgeClient(
        transport = LocalSocketTransport(),
        configSource = configSource,
        ioDispatcher = ioDispatcher,
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        // No-backup storage: the resume point belongs to this device and this bridge ring.
        cursorStore = FileCursorStore(File(context.noBackupFilesDir, CURSOR_FILE_NAME)),
        // No retry timer: a down bridge is tried again at an unlock, a screen on or a power event.
        connectTriggers = BridgeConnectTriggers.of(context),
        restartLedger = restartLedger,
    )

    private const val CURSOR_FILE_NAME = "bridge_event_cursor"
    private const val RESTART_MARK_FILE_NAME = "bridge_modem_restart_mark"

    @Provides
    fun provideBridgeRequests(client: BridgeClient): BridgeRequests = client

    @Provides
    @Singleton
    fun provideBridgeCommands(requests: BridgeRequests): BridgeCommands = BridgeCommands(requests)
}
