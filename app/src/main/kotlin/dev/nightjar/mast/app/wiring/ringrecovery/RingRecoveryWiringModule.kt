package dev.nightjar.mast.app.wiring.ringrecovery

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.recorder.SimIdTable
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.recorder.runtime.BootIdSource
import dev.nightjar.mast.replay.engine.RecordedReplaySource
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplayParts
import dev.nightjar.mast.replay.rescore.RescoreLog
import dev.nightjar.mast.replay.rescore.RescoreRunner
import dev.nightjar.mast.replay.rescore.Rescorer
import dev.nightjar.mast.store.recovery.RescoreRequest
import dev.nightjar.mast.store.recovery.RingReplay
import dev.nightjar.mast.store.wipe.BridgeRingClearer
import kotlinx.coroutines.Dispatchers
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the three ports that the database recovery and the data wipe leave open:
 * - [RingReplay]: the event ring of the bridge, sent again after a corrupt database was replaced.
 * - [RescoreRequest]: scores the events of the lost range again through the replay assembly.
 * - [BridgeRingClearer]: empties the bridge ring at "Remove all NightJar data".
 *
 * The bridge client is read at the first use, never while the graph is built.
 */
@Module
@InstallIn(SingletonComponent::class)
object RingRecoveryWiringModule {

    @Provides
    @Singleton
    fun ringReplay(
        requests: Provider<BridgeRequests>,
        bootIds: BootIdSource,
        sims: SimIdTable,
        clock: Clock,
    ): RingReplay = BridgeRingReplay(requests, bootIds, sims, clock)

    @Provides
    @Singleton
    fun bridgeRingClearer(requests: Provider<BridgeRequests>): BridgeRingClearer = BridgeRingClear(requests)

    @Provides
    @Singleton
    fun rescoreLog(@ApplicationContext context: Context): RescoreLog =
        FileRescoreLog(File(context.filesDir, RESCORE_LOG_FILE))

    @Provides
    @Singleton
    fun rescoreRequest(
        @ApplicationContext context: Context,
        source: RecordedEventSource,
        incidents: IncidentStore,
        log: RescoreLog,
        analyzers: Map<String, @JvmSuppressWildcards Provider<Analyzer>>,
    ): RescoreRequest = ReplayRescoreRequest(
        RescoreRunner(
            newRescorer = {
                // Provider.get makes a new instance for an unscoped binding, so no analyzer state
                // passes from the live pipeline.
                val parts = ReplayParts.fromAssets(
                    context.assets,
                    kotlinAnalyzers = { analyzers.mapValues { (_, provider) -> provider.get() } },
                )
                Rescorer(ReplayEngine(parts), incidents, log)
            },
            sourceFor = { fromMs, toMs -> RecordedReplaySource(source, ReplayRange(fromMs, toMs)) },
            dispatcher = Dispatchers.Default,
        ),
    )

    private const val RESCORE_LOG_FILE = "rescored_incidents.log"
}
