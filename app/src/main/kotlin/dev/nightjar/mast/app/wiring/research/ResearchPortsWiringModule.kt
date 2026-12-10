package dev.nightjar.mast.app.wiring.research

import android.content.Context
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.replay.EngineReplayPipeline
import dev.nightjar.mast.app.wiring.recorder3.EncryptedSliceFiles
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.detection.runtime.compile.AssetManagerAnalyzerSource
import dev.nightjar.mast.recorder.capture.ResearchModeFlag
import dev.nightjar.mast.recorder.replay.runner.ReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplayRunStore
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.research.captures.CaptureLibrary
import dev.nightjar.mast.research.livelog.data.RawConsoleStream
import dev.nightjar.mast.research.probe.ProbeBridge
import dev.nightjar.mast.research.replay.data.AnalyzerCatalog
import dev.nightjar.mast.research.replay.data.CaptureImporter
import dev.nightjar.mast.research.replay.data.ReplaySession
import dev.nightjar.mast.store.api.EncryptedFiles
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.export.bundle.ShareHelper
import dev.nightjar.mast.research.testrule.corpus.CorpusReplayRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.inject.Singleton
import dev.nightjar.mast.research.replay.data.ReplayRunner as ResearchReplayRunner

/**
 * Binds the data ports of the Research screens that the bridge client, the recorder and the store
 * can serve. Each port is an optional binding of the research module; binding it here turns the
 * screen on.
 *
 * - Probe: the read-only device probe of the bridge (`KIND_PROBE`).
 * - Live log: the raw research batches of the bridge client, while research mode is on. The
 *   normalized events come from the event bus, which is bound elsewhere.
 * - Replay: the recorder's isolated replay pipeline over recorded events, and the bundled
 *   analyzer versions.
 * - Test a rule: the corpus of imported captures, with the replay of the bundled analyzers.
 *
 * - Imported capture files and the corpus run: the bridge decodes a QMDL file offline
 *   ([BridgeCaptureEvents]) and the replay engine runs each analyzer version over the events.
 *
 * - Captures: the live log slices and the imported files ([StoreCaptureLibrary]).
 */
@Module
@InstallIn(SingletonComponent::class)
object ResearchPortsWiringModule {

    @Provides
    @Singleton
    fun probeBridge(commands: BridgeCommands): ProbeBridge = BridgeProbeBridge(
        probe = { timeoutMs -> commands.probe(timeoutMs) },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        monotonicMs = SystemClock::elapsedRealtime,
    )

    @Provides
    @Singleton
    fun rawConsoleStream(client: BridgeClient, research: ResearchModeFlag): RawConsoleStream = BridgeRawConsoleStream(
        batches = client.rawBatches,
        researchOn = { research.on().value },
        wallMs = System::currentTimeMillis,
    )

    /** Read on first use, off the main thread: every caller below switches to a background dispatcher. */
    @Provides
    @Singleton
    fun bundledDescriptors(@ApplicationContext context: Context): BundledDescriptors =
        BundledDescriptors { BundledDescriptors.read(AssetManagerAnalyzerSource(context.assets)) }

    @Provides
    @Singleton
    fun analyzerCatalog(@ApplicationContext context: Context, descriptors: BundledDescriptors): AnalyzerCatalog =
        BundledAnalyzerCatalog(descriptors, StringLookup.of(context), Dispatchers.IO)

    /** The offline decode of a capture file through the bridge. It reads and writes only its own folder. */
    @Provides
    @Singleton
    fun captureEvents(
        @ApplicationContext context: Context,
        commands: BridgeCommands,
        requests: BridgeRequests,
    ): BridgeCaptureEvents =
        BridgeCaptureEvents(
            folder = { File(context.noBackupFilesDir, BridgeCaptureEvents.FOLDER) },
            decode = { path -> commands.decodeCapture(path) },
            io = Dispatchers.IO,
            offlineDecode = OfflineDecodeSender { format, chunks, onResult ->
                requests.sendOfflineDecode(format, chunks, 0L, onResult)
            },
        )

    /** The slice folder of the recorder: the encrypted files that "Save last 5 minutes" writes. */
    private fun sliceFolder(context: Context): File =
        File(File(context.dataDir, "files"), EncryptedSliceFiles.FOLDER)

    @Provides
    @Singleton
    fun captureFileReplay(
        @ApplicationContext context: Context,
        events: BridgeCaptureEvents,
        importer: CaptureImporter,
        files: EncryptedFiles,
        pipeline: EngineReplayPipeline,
    ): CaptureFileReplay = BridgeCaptureFileReplay(
        events = events,
        open = { capture ->
            val sliceName = StoreCaptureLibrary.fileNameOf(capture.id)
            if (sliceName == null) {
                importer.open(capture)
            } else {
                val file = File(sliceFolder(context), sliceName)
                if (file.isFile) files.source(file) else null
            }
        },
        pipeline = pipeline,
    )

    /** The saved captures of the Captures screen: live log slices and imported files. */
    @Provides
    @Singleton
    fun captureLibrary(
        @ApplicationContext context: Context,
        raw: RawDao,
        files: EncryptedFiles,
        importer: CaptureImporter,
        session: ReplaySession,
    ): CaptureLibrary = StoreCaptureLibrary(
        slices = raw.observeSlices(),
        deleteRow = raw::deleteSlice,
        sliceFile = { name -> if (EncryptedSliceFiles.validName(name)) File(sliceFolder(context), name) else null },
        openSlice = files::source,
        imported = session.captures,
        stored = importer::stored,
        deleteImported = { id ->
            val gone = importer.delete(id)
            session.removeCapture(id)
            gone
        },
        exportDir = { ShareHelper.exportDir(context) },
        locationOf = { file -> ShareHelper.uriFor(context, file).toString() },
        io = Dispatchers.IO,
    )

    @Provides
    @Singleton
    fun corpusReplayRunner(
        descriptors: BundledDescriptors,
        events: BridgeCaptureEvents,
        pipeline: EngineReplayPipeline,
    ): CorpusReplayRunner = BridgeCorpusReplayRunner(descriptors, events, pipeline, Dispatchers.Default)

    @Provides
    @Singleton
    fun researchReplayRunner(
        @ApplicationContext context: Context,
        pipeline: ReplayPipeline,
        reader: RecordedEventReader,
        descriptors: BundledDescriptors,
        files: CaptureFileReplay,
        runs: ReplayRunStore,
    ): ResearchReplayRunner {
        val strings = StringLookup.of(context)
        return RecorderResearchReplayRunner(
            pipeline = pipeline,
            boots = { range -> reader.boots(range.fromMs, range.toMs, range.sims) },
            titleOf = { finding -> RecorderResearchReplayRunner.findingTitle(finding, descriptors, strings) },
            nowMs = System::currentTimeMillis,
            files = files,
            inputTypes = { analyzerId ->
                descriptors.all().firstOrNull { it.id == analyzerId }?.consumedEventTypes?.toSet().orEmpty()
            },
            ledger = StoreReplayLedger(runs, System::currentTimeMillis),
        )
    }
}
