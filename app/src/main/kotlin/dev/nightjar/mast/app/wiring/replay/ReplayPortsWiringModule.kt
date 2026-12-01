package dev.nightjar.mast.app.wiring.replay

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.replay.runner.ReplayForegroundNotice
import dev.nightjar.mast.recorder.replay.runner.ReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplayRunStore
import dev.nightjar.mast.recorder.replay.runner.ReplayRunner
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.store.api.ReplayDao
import dev.nightjar.mast.store.api.ReplayRunWrites
import kotlinx.coroutines.Dispatchers
import javax.inject.Provider
import javax.inject.Singleton
import dev.nightjar.mast.alerts.R as AlertsR

/**
 * Binds the replay ports of the recorder's replay runner.
 *
 * - [ReplayPipeline]: the replay engine over the recorded events, with new Kotlin analyzer
 *   instances for each segment. It runs on the default dispatcher.
 * - [ReplayRunStore]: the `replay_runs` table and the replay findings, with conditional writes.
 * - [ReplayForegroundNotice]: the progress notification of the `dataSync` foreground job, with a
 *   "Stop" button.
 * - [ReplayRunner]: for the "Stop" button and the screens that start or cancel a replay.
 */
@Module
@InstallIn(SingletonComponent::class)
object ReplayPortsWiringModule {

    @Provides
    @Singleton
    fun replayPipeline(
        @ApplicationContext context: Context,
        source: RecordedEventSource,
        analyzers: Map<String, @JvmSuppressWildcards Provider<Analyzer>>,
    ): EngineReplayPipeline = EngineReplayPipeline(
        assets = context.assets,
        source = source,
        // Provider.get makes a new instance for an unscoped binding, so no analyzer state
        // passes from the live pipeline or from an earlier segment.
        analyzers = { analyzers.mapValues { (_, provider) -> provider.get() } },
        dispatcher = Dispatchers.Default,
    )

    @Provides
    @Singleton
    fun replayPipelineApi(pipeline: EngineReplayPipeline): ReplayPipeline = pipeline

    @Provides
    @Singleton
    fun replayRunStore(runs: ReplayDao, writes: ReplayRunWrites, simIds: SimIdLookup): ReplayRunStore =
        StoreReplayRunStore(runs, writes, simIds)

    @Provides
    @Singleton
    fun replayForegroundNotice(@ApplicationContext context: Context): ReplayForegroundNotice =
        ReplayProgressNotice(context, AlertsR.drawable.nj_alert_small_icon)

    @Provides
    fun replayRunner(
        store: ReplayRunStore,
        pipeline: ReplayPipeline,
        reader: RecordedEventReader,
        clock: Clock,
    ): ReplayRunner = ReplayRunner(store, pipeline, reader, clock)
}
