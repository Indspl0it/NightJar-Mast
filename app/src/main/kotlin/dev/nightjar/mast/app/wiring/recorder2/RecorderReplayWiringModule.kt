package dev.nightjar.mast.app.wiring.recorder2

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.recorder.RecorderWiring
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.twog.OwnPositionSource
import dev.nightjar.mast.context.twog.TwoGPresenceLearner
import dev.nightjar.mast.context.twog.TwoGPresenceRecords
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.ui.onboarding.root.RecorderStartRequest
import dev.nightjar.mast.ui.onboarding.root.RootGrantObserver
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Joins the recorder replay, the 2G presence learner and the start on root grant to the app.
 *
 * - [RecordedEventReader]: the recorded events and gaps of the store.
 * - [TwoGPresenceRecords] and [OwnPositionSource]: the 2G presence table, the newest location fix
 *   and the Use location setting.
 * - [TwoGPresenceLearner]: one learner for the app, over the context records.
 * - [RecorderStartRequest]: starts the recorder wiring (the recorder controller and the jobs that
 *   join it to the store). A second request does nothing.
 * - App-start tasks: the root grant observer at [ROOT_GRANT_ORDER], then the 2G presence feed at
 *   [TWO_G_FEED_ORDER]. Both run after the recorder's place in the startup list.
 * - The incident change stream and the incident store are optional, so the graph is complete also
 *   in a build that does not bind them yet. The feed then uses what is there.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RecorderReplayWiringModule {

    @Binds
    abstract fun recordedEventReader(reader: StoreRecordedEventReader): RecordedEventReader

    @Binds
    abstract fun twoGPresenceRecords(records: StoreTwoGPresenceRecords): TwoGPresenceRecords

    @Binds
    abstract fun ownPositionSource(source: StoreOwnPositionSource): OwnPositionSource

    @BindsOptionalOf
    abstract fun optionalIncidentStream(): IncidentStream

    // The optional incident store is declared once in the app graph, by the incident screen
    // module. A second declaration here is not needed.

    companion object {
        /** The root grant observer starts right after the recorder's place. */
        const val ROOT_GRANT_ORDER: Int = AppStartOrder.RECORDER + 10

        /** The 2G presence feed starts after the root grant observer. */
        const val TWO_G_FEED_ORDER: Int = AppStartOrder.RECORDER + 20

        @Provides
        @Singleton
        fun twoGPresenceLearner(
            records: ContextRecords,
            store: TwoGPresenceRecords,
            position: OwnPositionSource,
            clock: Clock,
        ): TwoGPresenceLearner = TwoGPresenceLearner(records, store, position, clock)

        @Provides
        fun recorderStartRequest(wiring: Provider<RecorderWiring>): RecorderStartRequest =
            RecorderStartRequest {
                // False means it already runs: that is a done request too. A failure throws, so the
                // observer tries again.
                wiring.get().start()
            }

        @Provides
        @IntoSet
        fun rootGrantObserverTask(observer: Provider<RootGrantObserver>): AppStartTask = object : AppStartTask {
            override val name: String = "root_grant_observer"
            override val order: Int = ROOT_GRANT_ORDER

            // Launches its watch in its own scope and returns at once.
            override fun start() {
                observer.get().start()
            }
        }

        @Provides
        @IntoSet
        fun twoGPresenceFeedTask(
            feed: Provider<TwoGPresenceFeed>,
            @AppStartScope scope: CoroutineScope,
        ): AppStartTask = object : AppStartTask {
            override val name: String = "two_g_presence_feed"
            override val order: Int = TWO_G_FEED_ORDER

            override fun start() {
                feed.get().start(scope)
            }
        }
    }
}
