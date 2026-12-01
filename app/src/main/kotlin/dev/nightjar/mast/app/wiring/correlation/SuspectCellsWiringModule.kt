package dev.nightjar.mast.app.wiring.correlation

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider

/**
 * Starts the [SuspectCellsFeed] at app start, at the default place in the startup list. It runs in
 * the app-start scope, which lives as long as the process. When that scope ends, the feed sets the
 * suspect cells back to unknown; [SuspectCellsFeed.stop] does the same on request.
 */
@Module
@InstallIn(SingletonComponent::class)
object SuspectCellsWiringModule {
    @Provides
    @IntoSet
    fun suspectCellsFeedTask(
        feed: Provider<SuspectCellsFeed>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "suspect_cells_feed"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            feed.get().start(scope)
        }
    }
}
