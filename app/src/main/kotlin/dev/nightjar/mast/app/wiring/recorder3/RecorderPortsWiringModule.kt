package dev.nightjar.mast.app.wiring.recorder3

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.recorder.raw.RawCopyTriggers
import dev.nightjar.mast.recorder.raw.RawFrameBridge
import dev.nightjar.mast.recorder.raw.RawFrameStore
import dev.nightjar.mast.recorder.slice.QmdlBridge
import dev.nightjar.mast.recorder.slice.RawFrameSignal
import dev.nightjar.mast.recorder.slice.SliceFiles
import dev.nightjar.mast.recorder.slice.SliceStore
import dev.nightjar.mast.store.api.EncryptedFiles
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.RawDao
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Singleton

/**
 * Binds the ports of the raw frame copier and the QMDL slice writer.
 *
 * - The store ports go to the events, raw_frames and raw_slices tables.
 * - The slice files are encrypted files in filesDir/slices/.
 * - The bridge ports go to the bridge client: raw frame reads and modem log windows read the
 *   bridge raw data ring. They only read; nothing is sent to the modem.
 */
@Module
@InstallIn(SingletonComponent::class)
object RecorderPortsWiringModule {

    @Provides
    @Singleton
    fun rawFrameStore(events: EventDao, raw: RawDao): RawFrameStore = StoreRawFrameStore(
        eventsBetween = { fromMs, toMs, limit -> events.eventsBetween(fromMs, toMs, limit = limit) },
        framesByRefs = { bootId, refs -> raw.framesByRefs(bootId, refs) },
        insertFrames = { rows -> raw.insertFrames(rows) },
        wallMs = System::currentTimeMillis,
    )

    /** The events that wake a raw frame copy that waits: a new bridge session and a store commit. */
    @Provides
    @Singleton
    fun rawCopyTriggers(client: BridgeClient, events: EventDao): RawCopyTriggers = AppRawCopyTriggers(client, events)

    @Provides
    @Singleton
    fun rawFrameBridge(requests: BridgeRequests): RawFrameBridge = BridgeRawFrameBridge(requests)

    @Provides
    @Singleton
    fun qmdlBridge(requests: BridgeRequests): QmdlBridge = BridgeQmdlBridge(requests)

    /** One element for each raw modem log record on the bus: the event that appends to a running slice. */
    @Provides
    @Singleton
    fun rawFrameSignal(bus: EventBus): RawFrameSignal = RawFrameSignal {
        bus.events(EventFilter(types = setOf(EventType.ENCRYPTED_LOG_META))).map { }
    }

    /**
     * The slice folder under the same path as filesDir. Only the path is built: filesDir can make
     * the folder on disk, and this provider can run on the main thread. The folder is made at the
     * first slice, on the writer's thread.
     */
    @Provides
    @Singleton
    fun sliceFiles(@ApplicationContext context: Context, files: EncryptedFiles): SliceFiles =
        EncryptedSliceFiles(File(File(context.dataDir, FILES_DIR), EncryptedSliceFiles.FOLDER), files)

    private const val FILES_DIR: String = "files"

    @Provides
    @Singleton
    fun sliceStore(raw: RawDao): SliceStore = StoreSliceStore(raw)
}
